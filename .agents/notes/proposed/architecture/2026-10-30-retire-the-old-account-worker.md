# Agent Note: 旧账号 Worker 拆除前置条件与 team-hub 断言验签清单

Status: proposed

## Problem

宝宝，账号服务（[Server/README.md](../../../../Server/README.md)）此前作为 Cloudflare Worker（名称 `whale-account`，绑定路由 `account.dsh-market.com/*`，数据库 D1 `d0741262-7803-4902-ae78-5dff8ddc3134`）部署于边缘。现已完成自有服务器架构迁移（详见 [2026-10-30-account-service-on-our-own-host.md](../../implemented/architecture/2026-10-30-account-service-on-our-own-host.md)），新服务地址为 `https://account.chatwithai.icu`。

生产收尾阶段存在两项相互关联的关键任务需要核对与收敛：

1. **team-hub 断言验签与签发者切换**：team-hub（本仓卫星组件，Cloudflare Worker `dsh-team-hub`）接受账号服务签发的短期 ES256 JWS 断言来认人，依 Worker Secret `ACCOUNT_ISSUER` 决定信任源。账号服务换域名后，team-hub 若未同步更新，新域名签发的断言会因 `iss` 不匹配被拒。需要查清 team-hub 验签实现细节（是否拼装 JWKS 路径、是否缓存公钥、密钥轮转时如何反应），并制定具备可执行性与回滚能力的配置切换方案。
2. **旧 Cloudflare Worker (`whale-account`) 的稳妥拆除前置条件**：旧 Worker 承载着历史数据、自定义域名路由、DNS 解析、Zero Trust Access 应用以及 APNs / App Store 等高敏感私钥。直接一步到位删除可能引发不可逆数据丢失、遗留客户端断连或配对关系崩溃。需要系统盘点全部关联资源、厘清不可逆资产、制定客观验收门槛以及先停用后删除的渐进演进路径。

## Analysis

### 一、team-hub 断言验签机制核对

#### 1. `team-hub/src/` 中 `ACCOUNT_ISSUER` 的全部位置与实现行为

在 `team-hub/src/` 中，`ACCOUNT_ISSUER` 出现于以下两处文件：

- `team-hub/src/env.d.ts`（第 29 行与第 45 行）：在 `interface Env` 与 `declare namespace Cloudflare.Env` 中声明类型 `ACCOUNT_ISSUER?: string`。
- `team-hub/src/auth/account.ts`：
  - 第 26 行：`const issuer = (env.ACCOUNT_ISSUER ?? '').trim()`，从环境变量读取并裁边。
  - 第 28 行：`if (jwksUrl === '' || issuer === '' || audience === '') return null`，配置校验三元组缺失任意一项时返回 null，关闭断言认证端点。
  - 第 157 行：`if (claims.iss !== config.issuer)`，校验断言载荷时进行**逐字精确比对**（exact string equality）。
  - 第 193 行与第 227 行：在 `NOT_CONFIGURED` 异常中作为提示文案输出。

核心结论：
- **比对机制**：team-hub 严格比对断言中的 `claims.iss` 是否与 `ACCOUNT_ISSUER` 逐字完全相等，**绝不会**拿 `${ACCOUNT_ISSUER}/.well-known/jwks.json` 拼装 URL 去拉取 JWKS。
- **JWKS 地址来源**：JWKS 文档地址由另一个独立的 Worker Secret `ACCOUNT_JWKS_URL`（第 25 行：`const jwksUrl = (env.ACCOUNT_JWKS_URL ?? '').trim()`）完整指定。
- **公钥拉取与缓存策略**：公钥采用**实时动态拉取**。在每次收到请求校验断言时（`verifyAssertion` -> `selectVerificationKey` -> `fetchJwks`），均使用底层 `fetch(url, { headers: { accept: 'application/json' } })` 实时发起 HTTP GET 请求。代码层**没有**模块级内存缓存，**没有** KV 缓存，也**没有**使用 Cache API。Cloudflare Workers 全局 `fetch` 在未显式传参 `cf: { cacheTtl }` 时完全遵循上游服务器返回的 HTTP `Cache-Control` / `Expires` 缓存头。

#### 2. 账号服务更换断言签名私钥（JWK 轮转）时的系统行为

如果账号服务生成了一套全新的 P-256 私钥（即 JWK 重新生成、`kid` 变更）：

- **team-hub 无需重新部署，无需改动任何 Secret 或配置代码**。
- 原理：断言 JWS 头部包含签发私钥的 `kid`（`header.kid`），每次调用 `verifyAssertion` 时，team-hub 都会调用 `fetchJwks` 动态获取最新 JWKS 文档，并在数组中按 `candidate.kid === kid` 检索匹配的公钥（`jwks.find(...)`），最后调用 Web Crypto API `crypto.subtle.importKey` 动态导入该公钥进行 ECDSA-SHA256 验签。
- 只要账号服务在自己的 `ACCOUNT_JWKS_URL` 端点发布了带有新 `kid` 的公钥，team-hub 在下一次请求到达时即可自动读取并完成认人，整个过程对 team-hub 实例完全透明。

#### 3. `ACCOUNT_ISSUER` 切换方案与操作指令

由于 `ACCOUNT_ISSUER` 与 `ACCOUNT_JWKS_URL` 均强绑定账号服务域名，域名由 `account.dsh-market.com` 迁至 `account.chatwithai.icu` 时，**两项必须配套同步更新**。

##### 执行命令

```sh
cf workers secrets update ACCOUNT_ISSUER --worker dsh-team-hub --text "https://account.chatwithai.icu"
cf workers secrets update ACCOUNT_JWKS_URL --worker dsh-team-hub --text "https://account.chatwithai.icu/.well-known/jwks.json"
```

##### 能否立即执行说明（受限现状）

- **当前状态：CLI 命令暂无法执行**。目前 Cloudflare Workers API 正在对本账号持续返回 `HTTP 429 Too Many Requests`（实测 `cf dns records list` 与 `cf workers secrets update` 均触发 429）。
- **可行替代路径**：
  1. **首选（立即生效）**：登录 Cloudflare Dashboard 控制台，进入 `Workers & Pages` -> `dsh-team-hub` -> `Settings` -> `Variables and Secrets`，直接在 Web 界面中将 `ACCOUNT_ISSUER` 和 `ACCOUNT_JWKS_URL` 修改为新值并点击 Deploy 保存。Web 控制台操作不受 CLI API 频控封锁影响。
  2. **备选（命令行）**：待 Cloudflare API 频控计数窗口重置后（通常需等待数小时或次日），在终端执行上述两行 `cf workers secrets update` 命令。

##### 对既有会话的影响

- **对既有会话完全没有任何影响（零断连、零重登）**。
- 原理分析：team-hub 的会话管理由 `team-hub/src/auth/session.ts` 独立维护。断言通过后签发的 `access_token`（前缀 `th_usr_`）是基于 team-hub 自身的 HMAC 密钥（`SESSION_SECRET`）签发的短期令牌；`refresh_token`（前缀 `th_ref_`）哈希存储于 D1 数据库 `refresh_tokens` 表。日常业务鉴权（`authenticate`）仅校验 HMAC 与数据库中的会话有效性；令牌刷新（`rotateRefreshToken`）仅核验 D1 记录。全过程**完全不读取** `ACCOUNT_ISSUER` 与 `ACCOUNT_JWKS_URL`。
- 只有客户端发起全新的账号登录（`POST /auth/account`）或绑定新账号身份（`POST /auth/account/link`）时才会触发断言验签。

##### 回滚方式

若自托管新域名异常，执行逆向命令或在控制台将值切回：

```sh
cf workers secrets update ACCOUNT_ISSUER --worker dsh-team-hub --text "https://account.dsh-market.com"
cf workers secrets update ACCOUNT_JWKS_URL --worker dsh-team-hub --text "https://account.dsh-market.com/.well-known/jwks.json"
```

---

### 二、拆除旧 Cloudflare Worker (`whale-account`) 的前置条件与检查清单

#### 1. 涉及资源、Cloudflare 位置与检查命令清单（共 7 类资源）

| 序号 | 资源类型 | 资源标识 / 规格 | Cloudflare 位置 | 查询与核验命令 | 拆除处置动作 |
|---|---|---|---|---|---|
| 1 | Worker 脚本与部署 | `whale-account` | `Workers & Pages` -> `whale-account` | `cf workers list` / `cf workers deployments list --worker whale-account` | 归档代码与部署包，最终阶段执行删除 |
| 2 | Worker 触发路由 | `account.dsh-market.com/*` | `Workers & Pages` -> `whale-account` -> `Settings` -> `Triggers` -> `Routes`；或 Zone `dsh-market.com` -> `Workers Routes` | `cf workers triggers list --worker whale-account` | 先行禁用或解绑路由，阻断外网流量 |
| 3 | DNS 记录 | `account.dsh-market.com` (Zone: `dsh-market.com`, ID: `9a1714cc6448196474f82a973d2e71d0`) | Zone -> `dsh-market.com` -> `DNS` -> `Records` | `cf dns records list --zone dsh-market.com`（API 遇 429 时在控制台查看） | 配置过渡重定向（301/308），稳定后删除解析 |
| 4 | D1 数据库 | 名称 `whale-account`，ID `d0741262-7803-4902-ae78-5dff8ddc3134` | `Storage & Databases` -> `D1 SQL Database` -> `whale-account` | `cf d1 list` / `cf d1 info d0741262-7803-4902-ae78-5dff8ddc3134` | 严禁直接删除！导出 SQL 全量备份，保留只读闲置 90 天 |
| 5 | Zero Trust Access 应用 | `Whale account admin`（路径 `account.dsh-market.com/admin*`，AUD `01bb6acbf9875d183715cdb2d16f4b14b9e089834bdf22b10cbee78dce7ffaac`） | `Zero Trust` -> `Access` -> `Applications` | Cloudflare Zero Trust 控制台检查 | 旧域名无管理请求后下线策略与应用 |
| 6 | Worker Secrets（共 13 项） | `ADMIN_TOKEN`, `CONTACT_EMAIL`, `APPSTORE_IAP_KEY_ID`, `APPSTORE_ISSUER_ID`, `APPSTORE_PRIVATE_KEY`, `APNS_KEY_ID`, `APNS_TEAM_ID`, `APNS_BUNDLE_ID`, `APNS_PRIVATE_KEY_P8`, `RELAY_TOKEN_SECRET`, `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET`, `ACCOUNT_ASSERTION_KEY_JWK` | `Workers & Pages` -> `whale-account` -> `Settings` -> `Variables and Secrets` | `cf workers secrets list --worker whale-account` | 核实自托管环境（`/etc/whale/account.env`）已完整留存对应凭据后销毁 |
| 7 | 可观测性与日志 | Observability（开启状态，采样率 1.0） | `Workers & Pages` -> `whale-account` -> `Logs` / `Metrics` | 控制台日志与遥测面板 | 用于退役前监控遗留请求，随 Worker 删除销毁 |

#### 2. 「删了就回不来」的不可逆核心资产

以下数据存储在 D1 数据库 `whale-account` 中（表结构对齐 [Server/migrations/0001_account_schema.sql](../../../../Server/migrations/0001_account_schema.sql) 与 [Server/migrations/0004_identities.sql](../../../../Server/migrations/0004_identities.sql)），**一旦未经备份直接销毁，将造成不可逆业务灾难**：

1. **`pairing_vaults`（配对保险库数据）**：
   - 包含每个用户的端到端加密配对密文、nonce 与 key_id。
   - **后果**：该数据一旦丢失，所有存量移动端用户与 Mac 宿主之间的配对信任链全部断裂；由于密钥经由客户端端到端加密，服务端无法通过任何机制推导还原，用户必须强制全部重新扫码建立配对。
2. **`entitlements` 与 `subscriptions`（权益与购买历史）**：
   - 记录用户购买的 Pro 档位、试用消费标记（`trial_consumed_at`）、App Store 原始交易 ID（`original_transaction_id`）及生效期。
   - **后果**：丢失会导致所有付费用户的会员状态失效；即便部分 App Store 订阅可通过客户端 Restore Purchases 重算，但通过 Admin 手工赠送、非续期订阅或历史促销的权益将永久丢失。
3. **`users` 与 `identities`（用户主体与第三方身份关联）**：
   - `users.id` 是用户在系统中的唯一主体主键，也是 team-hub `members.account_user_id` 的外键引用。
   - `identities` 记录了 Apple `sub` 与 GitHub 数字 ID 到 `user_id` 的绑定。
   - **后果**：丢失后用户通过 Apple 或 GitHub 重新登录会被当作全新用户生成新的 `user_id`，历史绑定的 team-hub 会话、配对保险库和设置全部失联变成孤儿数据。
4. **`push_devices`（APNs 移动设备登记）**：
   - 记录已注册的 APNs `device_token` 与中继签名凭证。
   - **后果**：丢失后全部设备无法接收后台远程唤醒与状态推送，直至用户下一次主动启动 App。
5. **`ACCOUNT_ASSERTION_KEY_JWK` 历史签名私钥**：
   - 自托管环境必须持有完全一致的私钥或由新密钥完全接管；若自托管未备份且旧 Secret 被删，历史签发的断言公钥源将永久灭失。

#### 3. 判断「可以拆了」的客观条件与指标查法

在执行终结性删除前，必须**同时满足以下全部 4 项客观条件**：

##### 条件 1：数据全量迁移冷备与校验核验通过
- **指标**：D1 数据库已执行全量 SQL 导出，且六张核心业务表（`users`, `identities`, `entitlements`, `subscriptions`, `pairing_vaults`, `push_devices`）的行数与校验和与自托管 SQLite（`/var/lib/whale/account.db`）完全一致。
- **查法**：
  - D1 导出：`cf d1 export d0741262-7803-4902-ae78-5dff8ddc3134 --remote --output /var/backups/whale/d1_final_snapshot.sql`
  - 数据行数核验：在 D1 与自托管 SQLite 分别执行：
    ```sql
    SELECT 'users' as tbl, count(*) as cnt FROM users UNION ALL
    SELECT 'identities', count(*) FROM identities UNION ALL
    SELECT 'entitlements', count(*) FROM entitlements UNION ALL
    SELECT 'subscriptions', count(*) FROM subscriptions UNION ALL
    SELECT 'pairing_vaults', count(*) FROM pairing_vaults UNION ALL
    SELECT 'push_devices', count(*) FROM push_devices;
    ```
    比对两端输出数值必须 100% 对齐。

##### 条件 2：新自托管实例连续 14 天稳定运行且系统错误率为零
- **指标**：自托管新实例（`https://account.chatwithai.icu`）连续 14 天处于生产运行状态，`/healthz` 与 `/readyz` 探针可用性达到 100%，HTTP 5xx 故障率低于 0.01%。
- **查法**：
  - 在自托管主机检查 systemd 服务日志：`journalctl -u whale-account.service --since "14 days ago" -p err --no-pager | wc -l`（确认错误日志为 0 或仅为预期外部探测）。
  - 执行本地自愈探针测试：`curl -s https://account.chatwithai.icu/healthz`（确认返回 `{"ok":true}`）。

##### 条件 3：iOS 客户端新版发版上架且旧域名请求自然出清
- **指标**：内嵌新域名 `https://account.chatwithai.icu` 的客户端已在 App Store 正式发布；旧域名 `account.dsh-market.com` 的业务接口调用量在过去 7 天连续趋近于 0（或仅存低频爬虫）。
- **查法**：
  - Cloudflare Dashboard 路径：`Workers & Pages` -> `whale-account` -> `Metrics`。
  - 观察过去 7 天和 30 天请求总量图表（Requests by Status）。
  - 在 Workers Log Stream 中过滤以下核心业务端点：`POST /v1/auth/apple`、`POST /v1/auth/assertion`、`GET /v1/me`，确认无真实用户设备流量。

##### 条件 4：下游依赖（team-hub）已完成切换且验签无告警
- **指标**：team-hub 生产环境已成功配置新 `ACCOUNT_ISSUER` 和新 `ACCOUNT_JWKS_URL`；team-hub 日志中无 `ACCOUNT_UNAVAILABLE` 告警，且有新断言登录成功更新 `members.updated_at`。
- **查法**：
  - 检查 team-hub 生产运行时日志或在 D1 查询 `SELECT id, account_user_id, updated_at FROM members ORDER BY updated_at DESC LIMIT 5;`，确认最新活跃时间戳处于切换后时间区间。

#### 4. 「先停用再删」的渐进式五阶段退役路径

为规避直接销毁引发的服务中断风险，拆除流程必须严格遵循五阶段渐进路径推进：

```
阶段 1: 数据终结冷备与只读比对
       │
       ▼
阶段 2: 旧 Worker 降级为 HTTP 301/308 重定向与流量监控
       │ (观测期: 至少 14 天)
       ▼
阶段 3: 软拔线演练 (解绑 Route 48~72 小时观测)
       │ (无异常且无客诉)
       ▼
阶段 4: DNS 解析注销与 Zero Trust 策略清理
       │ (公网递归缓存出清: 7 天)
       ▼
阶段 5: Worker 彻底销毁与 D1 数据库闲置封存 (冷备保留 90 天)
```

##### 阶段 1：数据终结冷备与只读比对（Day 0）
1. 执行 D1 最终全量导出：`cf d1 export d0741262-7803-4902-ae78-5dff8ddc3134 --remote --output /var/backups/whale/account_d1_pre_teardown.sql`。
2. 将备份文件同步到自托管主机（`/var/backups/whale/`）与异地持久化存储中，设置只读权限（`chmod 400`）。
3. 校验比对两端表数据一致性。

##### 阶段 2：旧 Worker 降级为 HTTP 301/308 重定向与遗留流量监控（Day 1 ~ Day 14）
1. 不直接删除 Worker，保持 `whale-account` 部署，但将其代码替换为极简代理/重定向逻辑：
   - 对 `GET /.well-known/jwks.json` 与 `GET /legal/*` 请求返回 HTTP 301 永久重定向至 `https://account.chatwithai.icu/...`。
   - 对 `POST /v1/auth/*` 请求返回 HTTP 308 Permanent Redirect（保持 POST 动作与请求体），或作为反向代理透明转发至新服务器并输出带有 `[LEGACY_CLIENT_HIT]` 前缀的告警日志。
2. 保持此状态运行至少 14 天，通过 Cloudflare Workers Logs 严密监控是否有老版本客户端仍在发起认证。

##### 阶段 3：软拔线演练（Day 15 ~ Day 17）
1. 在 Cloudflare 控制台中临时禁用 Worker Route（或从 Zone 路由列表中解绑 `account.dsh-market.com/*`），使旧域名请求直接返回 Cloudflare 默认 404 或自定义 410 Gone 维护页。
2. 保持 48 至 72 小时拔线观察期。
3. 监控自托管服务器与 team-hub 是否出现突发异常或用户工单。如遇紧急未迁移客户端，可在 1 分钟内在控制台重新挂载 Route 恢复重定向代理，具备极低 RTO（恢复时间目标）。

##### 阶段 4：DNS 解析注销与 Access 策略清理（Day 18 ~ Day 24）
1. 拔线演练确认全网平稳后，进入 Cloudflare DNS 控制台，删除 `account.dsh-market.com` 的 DNS 解析记录（或修改为指向黑洞/停用代理）。
2. 在 Cloudflare Zero Trust 中删除 `Whale account admin` 应用程序定义。
3. 观察 7 天，等待全球公共递归 DNS 服务器的 TTL 缓存完全出清。

##### 阶段 5：Worker 彻底销毁与 D1 数据库闲置封存（Day 25+）
1. 在 Cloudflare 中删除 Worker：`cf workers delete whale-account`（或在控制台点击 Delete Worker），彻底释放 Worker 运算资源与绑定的 Secrets。
2. **D1 数据库处置**：**切勿立即删除 D1 数据库！** D1 数据库在无读写请求时不产生计算费用。将 D1 数据库保持原状闲置保留至少 90 天，作为生产灾备终极底线。
3. 90 天后若确认完全无审计追溯需求，再由管理员在控制台手动销毁 D1 数据库。

## Alternatives considered

- **直接一步到位删除 Worker 与 D1**：坚决否决。此做法直接抹杀 `pairing_vaults`、用户身份映射与权益数据，若有尚未更新的 App 客户端发起请求将遭遇硬性网络错误，且一旦自托管服务发生意外将彻底失去灾备恢复源。
- **新旧 Worker 长期双写同步**：否决。双写跨越 Cloudflare D1 与自托管 SQLite，引入分布式事务与两地写入一致性难题，严重违反奥卡姆剃刀原则与 YAGNI。
- **修改 team-hub 代码以支持同时兼容新旧两个 Issuer 列表**：否决。此举违反本次任务「不改动 team-hub 任何代码」的硬约束；且在架构决策 [2026-10-30-account-assertion-issuer-fixed-origin.md](../../implemented/architecture/2026-10-30-account-assertion-issuer-fixed-origin.md) 中已明确，保持单 Issuer 逐字精确比对是最清晰的最小故障隔离设计。
