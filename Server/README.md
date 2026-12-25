# Whale 服务端 · DeepSeek Harness (DSH) 遥控客户端的账号与中继服务

<p align="center">
  <img src="https://img.shields.io/badge/Go-1.23%2B-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Go 1.23+">
  &nbsp;
  <img src="https://img.shields.io/badge/storage-SQLite-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="SQLite">
  &nbsp;
  <img src="https://img.shields.io/badge/CGO-disabled-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="CGO disabled">
  &nbsp;
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue?style=flat-square" alt="License">
</p>

<p align="center">
  <strong>Whale 的可选后端：单个 Go 二进制加一个 SQLite 文件</strong><br>
  <em>账号登录 · 订阅权益 · 加密配对保险库 · 推送中继 · 自建中继准入</em>
</p>

服务端为 Whale 客户端提供账号、订阅、配对同步和推送中继。它是可选的：手机直接配对自己的 DeepSeek Harness (DSH) 宿主时不需要它，会话内容也从不经过它。

- **两个独立进程：** `accountservice` 管账号、权益与推送，`relayservice` 管自建中继；各有自己的库，只通过一条回环端点问答档位。
- **缺配置就关功能：** 除数据库路径与 bundle id 外，凭据都是可选的。缺哪一组，就只关掉那一条路径，其余端点照常。
- **服务端看不到配对凭据：** 配对保险库在手机上加密，服务端只存密文。

接口契约以 [`docs/account-and-subscription.md`](../docs/account-and-subscription.md) 为准；端点、环境变量与测试的完整说明在 [`go/README.md`](go/README.md)。

## 功能

- **登录**：Apple 与 GitHub，一个账号可以绑定多种登录方式。
- **订阅权益**：校验 App Store 与 Google Play 的购买和通知，统一写入权益。
- **配对保险库**：按宿主保存密文，供同一账号的手机同步。
- **推送中继**：代发 APNs 与 FCM，带去重和限流。
- **团队断言**：签发 5 分钟以内的 ES256 断言，供 Team Hub 认人。
- **管理页与法律页**：`/admin` 管理账号，`/legal/*` 渲染 `docs/legal/` 的正文。

## 快速开始

```sh
cd Server/go
go vet ./...
go test ./...          # 真 HTTP + 临时 SQLite 的集成测试
PORT=18787 DATABASE_PATH=/tmp/account.db APPLE_BUNDLE_ID=<bundle id> go run ./cmd/accountservice
```

迁移在进程启动时应用（账本表 `schema_migrations`）；法律页正文从仓库根下的 `docs/legal/*.md` 读取，目录由 `ResolveLegalDir` 按显式配置、工作目录、可执行文件位置依次探测。

## 部署

| 资源 | 值 |
|---|---|
| 服务 | 一个 Go 二进制，`/opt/whale-go/account/account-go`，systemd 单元 `whale-account-go.service` |
| 域名 | `account.chatwithai.icu`，nginx 终止 TLS 后转发到 `127.0.0.1:18787` |
| 数据 | 一个 SQLite 文件，路径由 `DATABASE_PATH` 指定 |
| 构建 | `cd Server/go && CGO_ENABLED=0 go build -trimpath -o account-service ./cmd/accountservice` |

线上位置：

| 项 | 线上位置 |
|---|---|
| 账号服务 | `/opt/whale-go/account/`（环境文件 `account.env`，单元 `whale-account-go.service`） |
| 团队中枢 | `/opt/whale-go/hub/`（环境文件 `hub.env`，单元 `whale-hub-go.service`） |
| 数据库 | `/var/lib/whale-go/account.db`、`/var/lib/whale-go/hub.db` |
| 登录 | 本机 SSH 别名 `dj`（`43.153.135.11`，用户 `ubuntu`，免密 `sudo`） |

### 管理页

`https://account.chatwithai.icu/admin` 认 `ADMIN_TOKEN`（请求头 `x-admin-token` 或查询参数 `?token=`）。下面这条从服务器环境文件取令牌并直接开页，值不经过剪贴板、也不进对话记录：

```sh
open "https://account.chatwithai.icu/admin?token=$(ssh dj "grep '^ADMIN_TOKEN=' /opt/whale-go/account/account.env | cut -d= -f2-")"
```

只看值：`ssh dj "grep '^ADMIN_TOKEN=' /opt/whale-go/account/account.env"`。

令牌只需要带在第一跳：开着令牌打开一次之后，服务把它种成一枚 `Path=/admin` 的会话 cookie（`HttpOnly`、`SameSite=Lax`，经 https 时再加 `Secure`），搜索、改档、停用这些表单提交与 303 回列表都靠它。理由见 [.agents/notes/implemented/bug-fix/2026-10-31-admin-page-token-lives-in-the-url-only.md](../.agents/notes/implemented/bug-fix/2026-10-31-admin-page-token-lives-in-the-url-only.md)。换过令牌之后要重新用带 `token=` 的地址打开一次。

没有凭据的请求会拿到 403 页：那一页自己列了三种凭据，并带一个令牌输入框——把令牌粘进去按「进入」，等价于在地址栏加 `?token=`，同样会种下这枚 cookie。

轮换：改 `account.env` 里的 `ADMIN_TOKEN=` 后 `sudo systemctl restart whale-account-go.service`，旧值立刻作废。`?token=` 会留在浏览器历史里，用完关掉标签页。

## 配置（值不入库，也不进文档）

全部配置都是环境变量，生产由 `/opt/whale-go/account/account.env` 经 systemd 的 `EnvironmentFile` 注入；逐条缺省值与作用见 [go/README.md](go/README.md) 的环境变量一节。下面只记每组缺省时关掉哪条路径：

- `ADMIN_TOKEN`：Access 之外的兜底管理凭证（请求头 `x-admin-token` 或 `?token=`）。没有它、也没有 Access 会话时，`/admin` 一律 403。
- `CONTACT_EMAIL`：法律页里 `{{CONTACT_EMAIL}}` 的替换值。未配置时页面照常 200 并把占位符原样显示，`/healthz` 的 `contactEmailConfigured` 为 `false`。
- `APPSTORE_IAP_KEY_ID` / `APPSTORE_ISSUER_ID` / `APPSTORE_PRIVATE_KEY`：App Store Server API 的 ES256 凭据。缺任意一项时 `GET /v1/me` 不查 App Store，照常返回现有结论，`/healthz` 的 `appStoreServerApiConfigured` 为 `false`。
- `APNS_KEY_ID` / `APNS_TEAM_ID` / `APNS_BUNDLE_ID` / `APNS_PRIVATE_KEY_P8`：推送中继的 APNs 凭据（与 team-hub 同名）。私钥只在环境里，不入库、不进日志与错误响应。缺任意一项时 iOS 的 `/v1/push/relay` 回 `503 NOT_CONFIGURED`，登记与状态查询照常工作。
- `FCM_PROJECT_ID` / `FCM_CLIENT_EMAIL` / `FCM_PRIVATE_KEY` / `FCM_ANDROID_APPLICATION_ID`：Android FCM HTTP v1 的服务账号与应用配置。缺任意一项时 Android relay 回 `503 NOT_CONFIGURED`；私钥和 OAuth token 只在进程内使用，不入库、不进日志。
- `GOOGLE_PLAY_PACKAGE_NAME` / `GOOGLE_PLAY_CLIENT_EMAIL` / `GOOGLE_PLAY_PRIVATE_KEY`：Android Publisher 服务账号与 package。通知还需 `GOOGLE_PLAY_NOTIFICATION_AUDIENCE` / `GOOGLE_PLAY_PUBSUB_SERVICE_ACCOUNT`；缺省时对应同步或通知路径关闭，不影响 App Store 与免费遥控。
- `RELAY_TOKEN_SECRET`：中继令牌的 HS256 密钥。缺它时 `/v1/push/*` 一律 `503 NOT_CONFIGURED`（签不出、也验不了那枚令牌）。
- `GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET`：GitHub OAuth App 的凭据。缺任意一项时 `/v1/auth/github` 与 `link(provider=github)` 一律 `503`（未配置即关闭这条登录方式，Apple 登录不受影响）。
- `ACCOUNT_ASSERTION_KEY_JWK`：短期断言的 ES256 签名私钥，值是一个完整的 P-256 私钥 JWK（`kty`/`crv`/`x`/`y`/`d`/`kid`）。私钥只在环境里，不入库、不进日志与错误响应；缺它时 `GET /v1/keys` 与 `POST /v1/auth/assertion` 一起 `503 {"error":"not_configured"}`，Apple 与 GitHub 两条登录路径一步都不读它。kid 与 x/y 与私钥同处一个值，所以 JWKS 的 kid 与 JWT header 的 kid 不可能是两份各自维护的事实。
- 这些名字只从进程环境读：没有任何一份清单文件需要同步声明，缺项在启动报告里按组打印（已配置 / 缺失），密钥本身永不打印。

## 契约边界

- `user`：`/v1/auth/apple` / `/v1/auth/github` / `/v1/me` 的 `user` 是同一形状，不含身份列表；绑定与解绑由 `POST /v1/auth/link`、`DELETE /v1/auth/link/:provider` 表达，响应是 `/v1/me` 的那个信封（没有 `sessionToken`）。
- `pairingVault`：账号没有 vault 行时 `/v1/auth/apple` 与 `/v1/me` 必须发 `null`，不能发 `{ "updatedAt": null }`（客户端 `PairingVaultStamp.updatedAt` 是非可选 `Date`，一个 null 会让整包解码失败）。

## 短期断言（team-hub 的认人凭据）

team-hub 不再自己判断「这个人是哪个成员」：账号服务签一枚 5 分钟以内的 ES256 断言，hub 取 JWKS 验签后按 `sub` 找已绑定的成员。两条端点：

| 端点 | 鉴权 | 响应 |
|---|---|---|
| `GET /v1/keys` | 公开 | `{"keys":[{"kty":"EC","crv":"P-256","kid":…,"alg":"ES256","x":…,"y":…}]}` |
| `POST /v1/auth/assertion` | 会话 bearer | `{"assertion":"<JWT>","expiresAt":<epoch 秒>}` |

断言的原文：

- header：`{"alg":"ES256","typ":"JWT","kid":<ACCOUNT_ASSERTION_KEY_JWK 里的 kid>}`。
- claims：`iss` 是配置好的固定 origin（`ACCOUNT_SERVICE_ORIGIN`，线上 `https://account.chatwithai.icu`；未配置时才退回请求 origin），`aud` 写死 `dsh-team-hub`，`sub` 是账号 `users.id`，`name` 是 `users.display_name`，`iat`、`exp`（`iat + 300`，不超过 5 分钟）、`jti`（每次新取）。
- 签名：P-256 上的 ECDSA-SHA256（JWS 的 ES256），公钥只经 `/v1/keys` 公布，私钥只在 `ACCOUNT_ASSERTION_KEY_JWK`。
- `expiresAt` 与 claims 的 `exp` 同值：客户端不必自己解 JWT 就知道什么时候该换。

码表：未登录调用 `POST /v1/auth/assertion` 是 `401 {"error":"unauthorized"}`；私钥未配置时两条端点都是 `503 {"error":"not_configured"}`。Apple 与 GitHub 登录不读这条配置，缺与不缺都不影响它们。

### iss 为什么必须是固定值（`ACCOUNT_SERVICE_ORIGIN`）

同一个服务会被多个主机名访问：反向代理后的公网域名、调试时直连回环、以及临时隧道地址。iss 若取 `new URL(request.url).origin`，App 用哪个主机名来请求，签出来的就是哪一个；team-hub 那边按 `ACCOUNT_ISSUER` 逐字比对、只配得下一个值，于是另一条路必然 401——签名本身有效，这不是安全漏洞，是部署期一定会踩的坑。

`ACCOUNT_SERVICE_ORIGIN` 是一个公开的环境变量（不是密钥：它与对外域名同值），生产值 `https://account.chatwithai.icu`，与 team-hub 的 `ACCOUNT_ISSUER` 逐字相同。换域名时两处一起改。

取值规则：

| 配置 | iss |
|---|---|
| 配了合法 origin | 恒等于它的 origin，请求走 workers.dev 还是自定义域名都不变。主机名大小写与结尾斜杠由 URL 归一（`https://ACCOUNT.Example.Test/` 签出 `https://account.example.test`），不会因为写法差异让逐字比对失败 |
| 未配置（`undefined`） | 退回请求 origin，与本配置上线前的行为一致；没有固定域名的部署可以留空 |
| 空串、裸域名、带路径 / 查询 / 片段、非 http(s) 的地址 | `POST /v1/auth/assertion` 回 `503 {"error":"not_configured"}`。不静默退回请求 origin：退回等于让 iss 重新跟着主机名漂移，那正是这里要修掉的坑。只关断言这一条路，Apple 与 GitHub 登录照常 |

## 安全模型

身份与登录方式的规则如下，它是 GitHub 登录与 `identities` 表的形状依据。

- **一个账号可以绑多种登录方式**：`identities(provider TEXT, subject TEXT, user_id TEXT, created_at INTEGER, PRIMARY KEY (provider, subject))`，一行一个外部身份，`idx_identities_user` 按 `user_id` 建索引。`provider` 目前有 `apple` 与 `github`；`subject` 是提供方侧不可变的主体标识——Apple identityToken 的 `sub`、GitHub 数值 id 的十进制串。登录认人只看这张表。`users` 不再保存任何单一来源的身份列：`migrations/0004_identities.sql` 删掉了原来的 `users.apple_sub`，删之前已把每条 sub 回填成一行 `apple` 身份。
- **三条合并规则，顺序不可换**（`internal/api/auth.go` 的 `signInWithGithub`）：
  1. `(github, subject)` 命中已有身份 → 用那个 `user_id` 登录；
  2. 没命中、但 GitHub 验证过的邮箱与某个账号的 `email` 相同（大小写不敏感）→ 不自动合并，`409 {"error":"link_required"}`；
  3. 都没命中 → 建新 `user`，同时写一条 `github` 身份。
- **邮箱相同为什么不自动合并**：GitHub 的邮箱是那边的人自己填、自己改的。只要邮箱相同就并号，谁先把邮箱改成别人的，谁就直接拿到那个账号——权益、配对 vault、推送设备全挂在原来那个人身上。所以这里只回一个「需要绑定」的码，由**已经登录**的那个人自己在会话里 `POST /v1/auth/link` 完成绑定：那一步证明了他对这个账号有控制权。可采信的邮箱只取 `GET /user/emails` 里 `primary` 且 `verified` 的那一条，`/user` 的 `email` 与未验证地址一律不参与判重（取不到就跳过判重，登录照常）。Apple 这条路没有这条判据，它的 `sub` 就是唯一依据，既有行为不变。
- **GitHub 的 code 只能换一次**：授权码在 GitHub 侧单次有效。服务端一次请求只兑换一次，失败不重试（重放换不出令牌，只会把一次失败变成两次），兑换被拒即 `401 unauthorized`。
- **redirectUri 必须与客户端一致**：服务端把请求里的 `redirectUri` 原样提交给 GitHub，不补默认值、不改写。GitHub 要求它与授权时用的那一个逐字一致，不一致就换不到令牌。
- **client secret 只在进程环境里**：`GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET` 只从进程环境读，不入库、不进日志、不出现在任何响应里。
- **未配置即关闭这条登录方式**：缺任意一项时 `/v1/auth/github` 与 `link(provider=github)` 回 `503 {"error":"not_configured"}`。这个判断在限流与任何数据库写入之前，用的限流 bucket 也与 Apple 分开（两边都是每 IP 每分钟 20 次），一次 GitHub 的风波占不到 Apple 的额度；Apple 那条路径一步都不读 GitHub 的配置。
- **解绑不得解到零种登录方式**：`DELETE /v1/auth/link/:provider` 在这是账号最后一条身份时回 `409 {"error":"last_identity"}`——会话一过期，这个账号就再也进不来了。解绑只命中会话本人名下的行，别人的身份一行都动不了。
- **会话模型不变**：仍然是不透明 bearer、库里只存 sha256、30 天滑动过期。`POST /v1/auth/github` 与 Apple 同一个信封（`sessionToken` / `expiresAt` / `user` / `entitlement` / `pairingVault`），Apple 的响应形状没有变。`user` 里没有、也不该有身份列表：公开形状是冻结的，客户端要判断「绑了哪些登录方式」是后续阶段的事。

端点码表，`{"error": "<码>"}`：

| 场景 | 状态 |
|---|---|
| GitHub 未配置 | 503 `not_configured` |
| 缺 `code` / `redirectUri` / `provider`，或 provider 不认识 | 400 `invalid_request` |
| 兑换被拒（含 redirectUri 不一致、码已被用过） | 401 `unauthorized` |
| 验证过的邮箱与已有账号相同 | 409 `link_required` |
| 这个身份已经属于别的账号 | 409 `identity_taken` |
| 本账号已绑同一 provider 的另一个身份 | 409 `provider_already_linked` |
| 解绑最后一条身份 | 409 `last_identity` |
| 解绑没绑过的 provider | 404 `not_found` |
| 未登录调用 link / unlink | 401 `unauthorized` |

## 结构

- `migrations/0001_account_schema.sql`：契约 §4 的表，逐字对应。
- `migrations/0002_rate_limits.sql`：限流计数表（实现内部，不属于账号数据契约）。
- `migrations/0003_push.sql`：推送中继的两张表（`push_devices` / `push_marks`，实现内部，形状见契约 §10.8）。
- `migrations/0004_identities.sql`：统一身份第一阶段的 `identities` 表、既有 Apple sub 的回填，以及去掉 `users.apple_sub` 的整表重建（见上「安全模型」）。
- `migrations/0007_googleplay.sql`：Play Pub/Sub messageId 去重表。
- `go/`：服务本体，逐文件职责见 [go/README.md](go/README.md)。路由与鉴权编排在 `internal/api/server.go`；登录、身份绑定与会话在 `internal/api/auth.go`；GitHub OAuth 在 `internal/api/github.go`；短期断言与 JWKS 在 `internal/api/assertion.go`；数据访问与权益重算在 `internal/store/`；推送中继在 `internal/api/push.go` 与 `apns.go`；法律页在 `internal/api/legal.go`。
- 法律页正文的唯一来源是仓库根下的 `docs/legal/*.md`：服务端在首次请求时读文件并缓存，不在服务端复制正文，也不在构建期烘焙。
- `scripts/gen-assertion-key.mjs` 生成 `ACCOUNT_ASSERTION_KEY_JWK` 需要的 P-256 私钥 JWK。

## 已知限制

- 中继的当日出口额度只在内存里累计，进程重启后归零。
- 未配置 APNs、FCM、App Store 或 Google Play 凭据时，对应端点返回 503 或跳过联机校验。

## 许可证

Apache License 2.0，见 [`LICENSE`](../LICENSE)。
