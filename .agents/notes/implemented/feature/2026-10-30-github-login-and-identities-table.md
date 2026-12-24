# Agent Note: 账号服务引入 GitHub 登录与 identities 身份表

Status: implemented

## Problem

账号服务最初仅有 Sign in with Apple 一种登录方式，外部身份标识直接作为单一列写在 users 表中。引入 GitHub 登录与支持多登录方式绑定后，原设计面临三个核心问题：一是用户表无法承载一对多身份关系，每增一种登录源都要改表，且无法表达动态绑定与解绑；二是若保留原有单一来源身份列，外部身份在系统内存在两处写入与判定点，必然产生状态不一致；三是 Apple 与 GitHub 的邮箱信任模型完全不同，GitHub 允许用户自由变更已验证的主邮箱，若邮箱相同即自动合并账号，改 GitHub 邮箱即可直接接管他人含付费订阅与配对 vault 的账号；同时 GitHub 依赖第三方 secret 配置与外网访问，其故障不能波及 Apple 登录。

## Decision

代码与测试在 Server/（提交 1b61c63）交付，契约冻结在 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md)。具体决策如下：

- **identities 表作为外部身份与登录认人的唯一依据。** 新增表 identities(provider TEXT NOT NULL, subject TEXT NOT NULL, user_id TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (provider, subject))，并在 user_id 上建索引 idx_identities_user。provider 目前支持 apple 与 github，subject 是提供方不可变主体标识（Apple identityToken 的 sub、GitHub 数值 id 的十进制串）。登录认人全部且仅以此表为准，外部登录方式成为账号之下的平级属性。
- **删除 users 原有单一来源身份列并整表重建。** 消除同一种事实的双重写入点，账号不再绑定「只有 Apple 一种来源」的假设。迁移分两步：先将既有用户的 Apple 身份回填至 identities 表（作为 provider='apple' 身份行），随后由于 SQLite 无法删除单列 UNIQUE 约束，按官方推荐整表重建 users 表，最后建立 idx_users_email 索引。
- **确立严格有序的三条合并规则，邮箱相同坚决不自动合并。** 登录执行三条顺序不可换的规则：(1) (github, subject) 命中已有身份 → 用那个 user 登录；(2) 没命中、但 GitHub 验证过的邮箱与某个账号相同（大小写不敏感）→ 409 link_required，拒绝自动合并；(3) 都没命中才建号。判重邮箱只认 GET /user/emails 里 primary 且 verified 的地址，/user 的公开 email 与未验证地址一律不参与。邮箱相同不自动合并的原因在于：GitHub 允许用户自行修改主邮箱，若自动合并，攻击者只要在 GitHub 验证修改邮箱，就能直接登入受害者账号并接管其 Plus/Pro 订阅权益与端到端配对 vault 密文；因此必须由已经在有效会话中的账号持有者通过 POST /v1/auth/link 主动完成绑定以证明控制权。
- **未配置 secret 即关闭该登录方式，故障域与限流完全隔离。** GITHUB_CLIENT_ID 与 GITHUB_CLIENT_SECRET 仅保存在 Worker secret，不入 D1、不进日志。缺任意一项时，POST /v1/auth/github 与 link(provider=github) 直接返回 503 not_configured。该判断在限流检查与任何 D1 读写之前执行；GitHub 路由配置独立限流 bucket（每 IP 每分钟 20 次），GitHub 侧的流量风波完全不消耗 Apple 登录额度，Apple 登录全流程不读取任何 GitHub 配置。
- **新增绑定与解绑接口，解绑拒绝解到零种登录方式。** 新增 POST /v1/auth/link（支持绑定 apple 或 github）与 DELETE /v1/auth/link/:provider。绑定只写 identities 身份行，不改 users 的 email 与 display_name；解绑只操作当前会话名下的身份行，若为账号最后一条身份则返回 409 last_identity，防止账号因会话过期而永久失联。
- **保持会话信封统一。** POST /v1/auth/github 与 POST /v1/auth/apple 返回完全一致的会话信封（sessionToken、expiresAt、user、entitlement、pairingVault），公开 user 实体不包含内部身份列表，保持既有客户端解码契约不变。

## Alternatives considered

- **在 users 表上扩展多列（如 github_id 等）**：每新增一种登录方式都要改 users 表结构与约束，且无法清晰表达同一个账号名下多重身份行的绑定、解绑与最少保留一种身份的生命周期逻辑。
- **GitHub 验证邮箱与既有账号相同则静默合并**：操作上看似减少一步，但导致严重的账号劫持隐患。攻击者在 GitHub 将主邮箱改成目标受害者邮箱后即可直接接管受害者的账号、订阅权益与配对 vault。
- **未配置 secret 时抛出 500 错误或依赖全局统一限流**：未配置属于部署期开关状态而非运行时异常，503 not_configured 语义精确且易于客户端识别并隐藏对应入口；共用限流 bucket 会导致针对 GitHub 的高频请求连带挤占 Apple 登录正常配额。
- **允许用户解绑全部登录方式**：解绑到零种登录方式后，一旦当前 30 天滑动会话过期，用户将永远无法再次登入该账号，导致其订阅权益与加密 vault 沦为死数据，因此必须强制拦截 last_identity。

## Consequences

- 账号体系与外部登录源彻底解耦，系统获得平滑扩展更多身份提供方的能力。
- 保证了账号资产安全，有效防范了针对订阅权益与配对 vault 的跨平台邮箱冒领劫持。
- 邮箱冲突用户需要经历一次「登录已有账号 -> 主动绑定 GitHub」的明确交互流程，带来一定的操作门槛，但换取了确定性的安全性。
- 部署需额外供给 GITHUB_CLIENT_ID 与 GITHUB_CLIENT_SECRET 两个 Worker secret；未配置时 GitHub 登录不可用，Apple 登录正常运行。
- 真实 GitHub OAuth 往返尚未在线上验证（测试采用本地 stub 假 GitHub），在 [docs/account-and-subscription.md §9](../../../../docs/account-and-subscription.md) 记录为未证明项。
