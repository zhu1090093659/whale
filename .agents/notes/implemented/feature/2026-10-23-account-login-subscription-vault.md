# Agent Note: 先用一把钥匙把门关上——个人中心、强制登录与三档订阅的十项裁定

Status: implemented

## Problem

用户要求把设置屏改成"个人中心"，并把它做成一条完整的商业链路：先接入 Apple 登录、登录之后才能用这个 App；账号与服务数据继续放 Cloudflare；要一个简单的后台用户管理；再加订阅——$2.99/月含 7 天免费试用，高级版 $9.99/月。

三件事撞在一起：

1. **这个 App 原本不需要任何人。** 协议 v1 的链路是"局域网/隧道直连宿主"，配对凭据只在本机 Keychain（[SecretStore](../../../../ios/Sources/RemoteKit/SecretStore.swift)），没有账号概念、没有服务端、仓库里也没有任何 Cloudflare 配置。
2. **强制登录会改变可用性契约。** 遥控从"离线可用"变成"依赖 Cloudflare 与 Apple 登录可用"，这是产品决定，不是实现细节——所以它必须由用户拍，且必须在契约里写死。
3. **订阅必须有服务端裁决。** 免费试用、档位、到期都归 StoreKit 与 App Store Server API，客户端只该显示结论；否则"离线改档"就是一行代码。

## Decision

契约见 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md)（API、D1 表、产品 ID、vault 格式、接缝类型全在那里）。十项裁定：

1. **登录墙是全 App 的**，未登录进不了 `TabView`，只有 Sign in with Apple、无游客路径（[WhaleApp.swift](../../../../ios/App/WhaleApp.swift) 的根视图二选一）。代价被明确接受：遥控不再离线可用。
2. **账号服务是 Cloudflare Worker + D1**，挂在 `account.dsh-market.com`，用 Worker **route** 而不是新增 DNS——`*.dsh-market.com` 已是挂在现存中继 Worker 上的通配记录，改 DNS 会动到别人的资产。
3. **会话是不透明 bearer**（32 字节随机、D1 只存 sha256、30 天滑动），不是 JWT：可撤销比无状态更重要，而 Worker 每次请求本来就要读 D1。
4. **限流用 D1 计数**，放弃 Durable Object（cf 的 DO 绑定/迁移在本仓未验证，配置失败会连带整个部署失败）与 Workers Rate Limiting binding（按 colo 近似，与"每 IP 每分钟 20 次"的硬计数语义不符）。代价是受控请求每次一次写。
5. **管理页是双层防护**：Cloudflare Access（邮箱 OTP）挡在 `/admin*`，Worker 再验 `Cf-Access-Jwt-Assertion`（JWKS 验签，aud 对应用），两者都不成立才退回 `ADMIN_TOKEN`。放弃"只依赖 Access"（应用误删即裸奔）与"信任 Access 注入的邮箱头"（头可伪造）。
6. **配对凭据跨设备共享，但服务端在密码学上解不开**：vault key 32 字节放 iCloud Keychain（`kSecAttrSynchronizable`），密文用 AES-GCM 256 加密 `{origin, deviceToken, deviceId, savedAt}` 后上传；服务端只存 `ciphertext/nonce/keyId`。放弃"服务端持主密钥托管"（泄露即失守所有宿主），也放弃"每次换机在宿主上重新批准"（那不是共享）。
7. **appAccountToken 与 `users.id` 同值**，由服务端在 `/v1/auth/apple` 与 `/v1/me` 回传；客户端优先用回传值、缺失退回 `user.id`。两边恒等，任何一侧都不会认不回人；通知认不到人只记 `appstore_events` + `audit_log`，不动 entitlement。
8. **权益由服务端裁定、客户端只读**；免费试用是 ASC 里的 introductory offer，不是客户端计时器。
9. **ASC 元数据用网页补，不用脚本硬刚**：App Store Connect API 密钥（App Manager 之前的角色）对订阅本地化/价格/首期优惠一律 403，且订阅 Create 只接受 `name + productId`（`groupLevel`/`subscriptionPeriod`/`reviewNote` 在 Create 与 PATCH 都 409）。脚本保留幂等骨架，元数据在网页补齐并逐项复核。
10. **中英混排不补丁式修**：Apple 的 `SignInWithAppleButton` 跟随进程首选语言、HIG 不许改文案；只翻登录墙会让"一屏中文一屏英文"，所以本地化单独排期，本轮保持英文外壳。

顺带修了一个**既有缺陷**：track-wide `DSActionButton` 的命中区只覆盖渲染文字，点控件中心无响应（Sign out / Delete account / Clear cache / Apply 全都受影响）。修法是 `face` 末尾加 `.contentShape(Rectangle())`，并用"点几何中心"的 UI 用例证明（`DeleteAccountConfirmUITests`）。

## Alternatives considered

- **JWT 会话**：省一次读，但撤销要维护黑名单，等于把一次读换成一张表。
- **Durable Object 限流**：语义最正，但 cf 的 DO 在未验证配置下会让部署整体失败——先用 D1 换可用性。
- **服务端托管配对令牌（可解密）**：实现最省、任何设备都能取回，但服务端被入侵等于所有宿主失守，与"账号只用于登录/订阅/vault"的边界冲突。
- **把 vault key 直接用 Apple 登录派生**：identity token 每设备不同、也不稳定，派生不出可同步的密钥；iCloud Keychain 才是 Apple 提供的同步通道。
- **用脚本建 App 记录**：App Store Connect API 没有这个端点（只有 PATCH），只能网页建——这条是硬限制，不是选择。

## Consequences

- 遥控失去了"不需要任何人也能用"。这是用户明确接受的价格，写进契约 §1。
- 服务端多了一条"每请求一次 D1 读"的路径（会话校验 + 限流写），冷启动延迟随 edge 走。
- `iCloud Keychain 关闭`的用户拿不到 vault：表现为 `.needsPairing`，给"Pair on this device"入口，**不删任何已存凭据**。
- 本地 `.storekit` 只在 Xcode Run action 生效（XcodeGen 只写 LaunchAction），所以 UI 用例与 `simctl launch` 都拿不到本地产品，订阅段显示 `Not available in this store`——ASC 审核截屏因此要另走 Test Plan / GUI Run。

## 未证明（不得当成已证明）

- **Sign in with Apple 的真机端到端已经完成**（2026-10-23）：账号持有人在 iPhone 17 上亲手点了系统面板，生产 D1 里出现 `users: 1`、`sessions: 4`、`entitlements: 1`。仍然未证明的是"无人值守自动化"这条路——系统面板不可自动点，测试只能走 DEBUG 夹具。
- **首登曾经 100% 失败，且是契约接缝的锅**：服务端 `pairingVault` 发 `{"updatedAt": null}`，客户端 `PairingVaultStamp.updatedAt` 是非可选 `Date`，整包解码失败 → 登录墙报「The account service answered something this version cannot read.」。已在服务端改成没有 vault 时发 `null`（`d0d6deb`），并加了 4 条形状测试（其中一条显式断言响应体不出现 `"updatedAt":null`）。这条写进这里，是因为"契约先行、两边并行实现"最容易漏的正是空值形状。
- 真机 UI lane 当前跑不起来：`WhaleUITests-Runner` 在 iPhone 17 上 `Early unexpected exit … code 74`（DTX 通道没建起来）；UI 证据来自 Duo 模拟器。
- iCloud Keychain 跨设备同步（需两台真机、同一 Apple ID）；vault 的规则由注入桩证明。
- App Store Server Notifications V2 的真实投递；本机只证明算法与分支（Apple 根证书为信任锚）。
- App Store Server API 的真实查询：密钥被 Apple 401，尚未拿到一次真实响应。
- 真机 StoreKit 沙盒购买；ASC 两条订阅已建出并补齐元数据，但"添加以供审核 + 随版本提交"仍需先有构建上传。
