# Agent Note: Go 重写必须守住的外部契约与本次踩过的坑

Status: proposed

## Problem

账号服务（`Server/`）先后有两个实现：Cloudflare Worker 与搬到自己服务器上的 Node 版（`standalone/`）。现在决定用 Go 重写并由第三个实现取代它们，两版旧实现随之下架。

重写本身不难，难的是**外部还有两端已经按现有契约写好并上线**：iOS App（`Remote/`）与桥插件（`dsh-web/packages/dsh-remote-bridge`）。它们只认 HTTP 的形状，不认你用哪种语言、哪种运行时。所以 Go 版可以自由选择内部实现，但下面这些**字节级的对外事实**必须逐字保持，否则一端换了语言、另一端还在按旧形状说话。

## 必须逐字兼容的对外契约

### 1. 推送中继（docs/account-and-subscription.md §10 是唯一对齐源）

四个端点，路径、请求体键名、响应键名、错误码都不能改：

| 方法 | 路径 | 鉴权 |
|---|---|---|
| POST | `/v1/push/devices` | 用户 session bearer |
| DELETE | `/v1/push/devices/:token` | 用户 session bearer |
| POST | `/v1/push/relay` | `Authorization: Bearer <relayToken>` |
| GET | `/v1/push/status` | `Authorization: Bearer <relayToken>` |

三条要点：
- `relayToken` 的作用域是 `(userId, fingerprint)`，有效期 90 天，同一作用域重复登记复用同一枚（未过期就不换）。桥把它存在自己的设备行上，**不存 Apple 私钥**。
- `/v1/push/relay` 的响应永远是 200 + `{ok, delivered, dead}`，除非 relayToken 无效（401）。APNs 的任何失败都不许变成 4xx/5xx——桥那边是按「失败即吞」写的。
- 去重限流：同 `(userId, fingerprint, sessionId, event)` 30 秒、同 `(userId, fingerprint, sessionId)` 10 秒、同 `(userId, fingerprint)` 每分钟 30 条。超出的丢弃，不排队不补发。

### 2. 通知与实况卡的载荷（协议 §28.4 / §29.3）

- 通知：`{"aps":{"alert":{"title","body"},"sound":"default"},"w","s","st","url"}`。`w` 是工作区短名，有才写；`url` 恒为 `whale://session/<sessionId>`。
- 实况卡：`aps` 的键是 `timestamp` / `event` / `content-state` / `stale-date` / `relevance-score`，`dismiss` 为真时多一个 `dismissal-date`。`content-state` 由桥算好原样透传，服务端**不要重新构造**。
- APNs 头：通知 `apns-topic=<bundle>`、`apns-push-type=alert`；实况卡 `apns-topic=<bundle>.push-type.liveactivity`、`apns-push-type=liveactivity`、`apns-expiration=0`。

### 3. 断言与公钥

- 公钥端点必须能在 `/.well-known/jwks.json` 上取到（nginx 现在做的是别名转发；Go 版建议直接实现这条标准路径，把别名删掉）。
- 返回体形状：`{"keys":[{"kty","crv","kid","alg","x","y"}]}`，`kid` 由 `sha256(x + "." + y)` 的 base64url 前 16 位派生。**任何情况下不得出现 `d`/`p`/`q`**。
- `/v1/auth/assertion` 签发短期 JWS，team-hub 按 `kid` 动态拉 JWKS 验签（每次实时拉，无缓存）。换密钥它自动跟上，**但它的 `ACCOUNT_JWKS_URL` 与 `ACCOUNT_ISSUER` 两个 secret 必须指向新域名**。

### 4. 会话与权益

- `/v1/me` 的响应形状被客户端解析死：`{user:{id,appAccountToken,email,emailIsPrivate,displayName,createdAt}, entitlement:{tier,source,trialEndsAt,expiresAt}, pairingVault}`。只许**新增**键，既有键一个都不能少、不能改名。
- tier 取值 `free`/`plus`/`pro`，比较用 rank。
- 错误信封 `{ok:false, code, message?}`，`code` 是下划线小写；401 `unauthorized`、403 `suspended`、503 `NOT_CONFIGURED`。

## 这次踩过的坑（Go 版会重踩）

1. **APNs 只认 HTTP/2。** Node 的 fetch 走 HTTP/1.1，导致每次投递在握手阶段就断，日志只剩一行 `fetch failed`，极难定位。对照实验：`curl --http2` 拿 `2 405`（通），`node -e fetch(...)` 抛 `TypeError`。Go 的 `net/http` 对 TLS 的 HTTP/2 支持良好，但 **不要用会被降级到 HTTP/1.1 的自定义 Transport**，必要时 `Transport.ForceAttemptHTTP2 = true` 或直接用 `golang.org/x/net/http2`。
2. **JWKS 路径不是标准路径，是一个 8 字符短串。** team-hub 那边已经按 `/.well-known/jwks.json` 写了文档，我们靠 nginx 别名兜住。Go 版直接实现标准路径最省事。
3. **macOS 打包会把 `._*` 元数据塞进迁移目录**，迁移器把它当迁移执行，`_migrations` 表里多出四条垃圾记录。传输与构建时都要排除。
4. **Docker 的 env_file 不支持多行值**，APNs 的 PEM 必须压成单行（`\n` 字面量），或者在代码里接受转义换行。现有实现是后者。
5. **Cloudflare 的 Workers/DNS API 对这个账号长期 429**，任何依赖 `cf` 改线上的操作都要准备 Dashboard 手动路径。
6. **签发前必须同步订阅状态**（needsRefresh / App Store Server API），不能只读库里的 `entitlements` 行——否则会给刚退款的人签出新许可证。这条已写进 Pro 闸门的设计稿。

## 数据迁移：不可逆的资产

旧 D1 里六张表，其中五张**丢了就无法重建**：

| 表 | 后果 |
|---|---|
| `pairing_vaults` | 端到端加密的配对保险库。丢了全网配对彻底失效，且**无法推导** |
| `entitlements` / `subscriptions` | 付费权益与 App Store 交易历史 |
| `users` / `identities` | 用户主体与 Apple/GitHub 身份映射 |
| `push_devices` | APNs 设备登记（丢了只是要重新登记，可恢复） |

迁移前必须导出全量 SQL，并逐表比对行数与关键字段。退役清单见 [旧账号 Worker 拆除清单](2026-10-30-retire-the-old-account-worker.md)。

## Alternatives considered

- **不做交接，让 Go 版直接读代码反推契约。** 否决：契约散在三处（协议文档、服务端实现、桥与 App 的解析代码），反推的成本远高于读一页清单，而且反推错的地方只会在线上炸出来——推送发不出去、或者通知里少了 `w` 这种一个字段的差别。
- **把 Node 版保留为并行实现，Go 版逐步替换。** 否决：两套实现同时对外，任何契约变动都要改两遍，而这次改动的动因正是维护面太大。数据只有一个源，进程只该有一个。
- **先写 Go 版再补契约文档。** 否决：桥与 App 已经在跑，Go 版上线当天就要对上它们的解析形状，文档必须先于实现存在。

## 现在的部署形态（Go 版可以直接替换掉）

- 服务器 `dj`（`43.153.135.11`），Ubuntu 24.04，2G 内存，Docker 已启用
- 线上：`/opt/whale-account/`，容器 `whale-account:dj` 绑 `127.0.0.1:8788`，数据卷 `whale-data`，SQLite 在 `/data/whale.db`
- nginx 站点 `/etc/nginx/sites-available/whale-account`，反代 + certbot 证书（到 2027-01-28，自动续期）
- DNS：`account.chatwithai.icu` A → `43.153.135.11`，灰云

Go 版上线时，把这个容器换掉、保留数据卷与 nginx 站点即可；证书与 DNS 不用重做。
