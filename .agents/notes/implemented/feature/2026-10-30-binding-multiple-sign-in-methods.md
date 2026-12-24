# Agent Note: 客户端支持多登录方式绑定与解绑管理

Status: implemented

## Problem

在 [2026-10-30-github-login-and-identities-table.md](2026-10-30-github-login-and-identities-table.md) 中，服务端建立了 `identities` 身份表并提供了绑定与解绑接口，但该模型尚未暴露给客户端，用户端无法感知与管理账号绑定的多种登录源。将这套身份模型落地至客户端与交互界面时，面临四个具体问题：

1. **凭据列表可见性缺失**：原 `GET /v1/me` 及登录接口（`POST /v1/auth/apple`、`POST /v1/auth/github`）的响应信封仅返回 `user`、`entitlement` 与 `pairingVault`，客户端无法获知当前账号已绑定了哪些登录渠道。
2. **敏感标识泄露与模型边界**：底层数据表包含平台侧唯一主体标识（`subject`，如 Apple 的 sub、GitHub 的数值 ID），此类内部凭据若随列表暴露给客户端，既违背最小数据暴露原则，又可能诱导客户端逻辑耦合第三方内部 ID。
3. **接口响应契约与状态同步**：绑定与解绑接口属于写操作，服务端路由沿用既有 `profileResponse` 结构，响应本身不携带更新后的身份列表，客户端在操作完成后需要明确的状态刷新机制。
4. **单登录源账号的解绑死路**：服务端为保护账号不变成死号，设置了 `409 last_identity` 拦截（禁止解绑最后一种登录方式）。纯 GitHub 注册登录的用户在设置中若没有绑回 Apple 的通道，将永远无法更换或解除 GitHub 绑定，形成流程死锁。

## Decision

代码与契约分别在服务端（提交 `cfcd1f5`）、文档（提交 `5efaefd`）与客户端（提交 `15f0783`）完成交付，具体决策如下：

- **服务端在 `GET /v1/me` 与登录响应顶层暴露 `identities` 数组**。在 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md) 契约中，`GET /v1/me`（`meEnvelope`）与 `POST /v1/auth/apple`、`POST /v1/auth/github` 响应顶层增加 `identities` 字段。数组元素结构为 `{provider, createdAt}`，`createdAt` 为 epoch 秒（与 `expiresAt` 同口径）；列表依 `createdAt` 升序排列（先绑定的在前），时间相同时按 `provider` 字典序排列；未绑定任何额外方式时为空数组 `[]` 而非 `null`。若 Apple 注册账号后续认回 GitHub，数组按序包含 `apple` 与 `github` 两项。
- **坚决不向客户端暴露 `subject`，客户端模型主动防御**。服务端的身份列表序列化严格排除 `subject`；客户端 `RemoteKit/Account/` 中的 `AccountIdentity` 结构仅定义 `provider` 与 `createdAt`。即使服务端未来意外多下发该字段，客户端解码器也直接忽略，绝不读入模型层。
- **解绑采用 RESTful 路径 `DELETE /v1/auth/link/{provider}`**。遵循标准 HTTP 资源语义，以 DELETE 动词针对指定 provider 身份资源执行删除，明确与创建绑定的 `POST /v1/auth/link` 区分。
- **明确 link/unlink 响应契约，客户端在变更后重新拉取 `/v1/me` 刷新**。服务端 `POST /v1/auth/link` 与 `DELETE /v1/auth/link/{provider}` 的成功响应统一返回 `profileResponse`，其结构不包含 `identities`（仅 `handleMe` 的 `meEnvelope` 与登录接口才打包 `identities`）。客户端 `AccountStore` 认同此真实契约，在成功接收响应后通过 `refresh()`（重新调用 `GET /v1/me`）获取最新身份数组，不要求服务端为单个写操作特化信封。
- **客户端 Settings 账号组提供双向管理，补齐「Link Apple」闭环**。在 `Remote/App/Account/AccountSection.swift` 中：
  - 遍历展示已绑定的身份行，展示绑定相对时间（如 `Linked 3 hours ago`），每行提供独立的 `Unlink` 按钮；
  - 对未绑定的服务分别提供「Link GitHub」（通过系统浏览器走 OAuth 授权）与「Link Apple」（通过 `SignInWithAppleButton(.continue)`）两个入口；
  - 针对只绑了 GitHub 的账号，补充「Link Apple」使得用户拥有添加第二种登录方式的入口，从而能够正常闭环解绑或更换 GitHub 账号，彻底解开 `last_identity` 死锁；
  - 在未收到服务端明确的 `identities` 数组前（如旧版本服务缺失字段），客户端不绘制任何绑定方式，防止臆测展示错误的未绑定状态；将 `409` 冲突精确映射为 `identity_taken`、`provider_already_linked`、`last_identity` 等单句错误横幅展示在列表下方。
- **真机闭环验证**。在物理机 iPhone 17（2026-10-30 14:17）上完成真实流程验证：Settings 账号组同时展示 `Apple / Linked 3 hours ago` 与 `GitHub / Linked 5 minutes ago` 两个条目及对应 Unlink 按钮，其中 GitHub 条目经由真实 OAuth 浏览器授权绑定成功落地。

## Alternatives considered

- **让 link/unlink 接口直接返回包含 identities 的信封**：曾考虑修改服务端的 `POST /v1/auth/link` 和 `DELETE /v1/auth/link/{provider}`，让其直接返回包含 `identities` 的完整信封，省去客户端一次 `GET /v1/me` 往返。但服务端底层 `meResponse` 统一返回 `profileResponse`（供多个内部与资料接口共用），若仅为 link/unlink 扩充信封将破坏类型一致性；且绑定/解绑是极低频操作，客户端操作成功后重新取一次权威的 `GET /v1/me` 既保持了服务端各接口契约的简洁，又保证了客户端状态的最终一致性。
- **在 identities 数组中透传 subject**：曾考虑将服务商的稳定唯一标识（Apple 的 sub 与 GitHub 的数值 ID）下发至客户端。但 `subject` 是服务端识别与关联账号的底层敏感凭据，客户端展示与交互仅需要知道「是哪家提供商」和「何时绑定的」，展示内部 ID 对终端用户无意义且存在隐私与信息泄露风险，因此坚持在接口层与模型层双重剔除。
- **解绑采用 `POST /v1/auth/unlink` 或在 POST 请求体中传入 action 字段**：曾考虑将解绑统一收敛在 POST 方法中以规避某些特殊网络代理对 DELETE 请求的限制。但 iOS 客户端与自营服务端之间的交互受控，标准的 `DELETE /v1/auth/link/{provider}` 语义清晰，直接将身份提供商作为资源路径处理，比在 POST body 中解析操作动词更符合架构规范。
- **仅提供「Link GitHub」而不提供「Link Apple」**：曾考虑按常规思路仅在已有 Apple 账号上提供绑定 GitHub 的能力。但这会导致纯 GitHub 注册的用户面临无法解绑当前 GitHub 登录（受服务端 `last_identity` 拦截）且无处绑定 Apple 的死锁困境。增加「Link Apple」入口是打通双向自由流转、消除孤儿账号的必要设计。
- **客户端在收到 200 响应后直接进行本地乐观更新**：曾考虑在绑定或解绑成功后，直接在客户端本地数组增删元素而不发起网络请求。但列表展示依赖服务端权威生成的 `createdAt` 时间戳与严格排序，本地模拟时间戳极易产生显示跳变；直接调用 `GET /v1/me` 能够确保本地列表与服务端持久化状态绝对一致。

## Consequences

- 客户端在设置中获得了完整的登录方式查看与增删管理能力，多身份绑定功能真正对终端用户可用。
- 账号体系消除了单登录源无法解绑的死路，用户可以在 Apple 与 GitHub 间自由配置备用登录手段，提升了账号容灾能力。
- 确立了最小暴露原则，数据传输层与客户端模型层均杜绝了 `subject`，避免了底层身份凭证泄露风险。
- 绑定与解绑操作在客户端多产生了一次 `GET /v1/me` 的查询开销，但由于其属于极低频配置动作，网络开销完全在可接受范围内，换取了接口职责的清晰与数据的强一致。
