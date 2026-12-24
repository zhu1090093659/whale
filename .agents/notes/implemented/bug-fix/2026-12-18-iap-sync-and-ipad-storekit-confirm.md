# Agent Note: 修复 1.0.2 (5) 订阅链路缺口与客户端交易即时同步

Status: implemented

## Problem

`1.0.2 (5)` 在 2026-12-17 的 App Review（`Submission ID: 8775c421-f5e1-4260-922a-919129cfa335`，测试设备 iPad Air 11-inch M3 / iPadOS 27.3）触发 Guideline 2.1(b) 拒审：审核截图显示设置页两条订阅均为 `Not available in this region` 且订阅按钮置灰，Apple Sandbox `notifications/history` 近 7 天为 0 条。

联合核查 ASC 后台、线上 `dj` 日志与客户端代码后，发现同一条计费链上存在五处实缺口：

1. **ASC 商务协议未生效**：付费 App 协议停留在「等待用户信息」（缺少银行账户与 W-9 税务表），导致 StoreKit 无法下发任何商品。
2. **ASC 通知回调仍指向旧域名**：App Store 服务器通知 V2（生产与沙盒）仍填着旧 Cloudflare Worker 地址 `account.dsh-market.com`，而非现网 `account.chatwithai.icu`。
3. **现网服务端两项漏配/漏迁**：`dj` 环境文件未开 `APPSTORE_ALLOW_SANDBOX=1`（会导致审核与 TestFlight 的沙盒通知被拒为 403），且未部署 [0006_multi_host_vault.sql](../../../../Server/migrations/0006_multi_host_vault.sql)，导致审核员登录后 `GET /v1/pairing/vaults` 返回 500。
4. **客户端购买与恢复缺少即时回传**：[BillingStore.swift](../../../../ios/Sources/RemoteKit/Billing/BillingStore.swift) 成交后仅拉 `GET /v1/me` 等异步 S2S webhook，在通知尚未送达前档位仍滞留 `free`，且不回写顶部账号卡片的 `account.entitlement`。
5. **iPadOS 多场景购买锚点与重试缺失**：[StoreKitGateway.swift](../../../../ios/Sources/RemoteKit/Billing/StoreKitGateway.swift) 调用无场景参数的旧 `product.purchase(options:)` 且每次点击重复请求 `Product.products(for:)`；[SubscriptionSection.swift](../../../../ios/App/Account/SubscriptionSection.swift) 未暴露 `productsError` 与重试入口。

## Decision

1. **新增认证端点 `POST /v1/billing/appstore/sync`**：在 [appstorenotify.go](../../../../Server/go/internal/api/appstorenotify.go) 与 [billing.go](../../../../Server/go/internal/store/billing.go) 复用既有 Apple 根证书链验签（`verifySignedPayload`）、`bundleId` 校验、`AllowAppStoreSandbox` 开关与 `subscription_watermarks` 乱序防回退门禁，校验 `appAccountToken` 归属（缺省时仅允许认领未被他人占用的交易）后事务内落库并重算权益，立即返回 `{ entitlement }`。
2. **客户端接入即时同步、场景锚定与缓存**：
   - [StoreKitGateway.swift](../../../../ios/Sources/RemoteKit/Billing/StoreKitGateway.swift) 缓存已拉取的 `Product`，在 UIKit 平台优先使用 `product.purchase(confirmIn: scene, options:)` 绑定当前活跃 `UIWindowScene`，并把 `verification.jwsRepresentation` 随 `PurchaseOutcome.success` 与 `currentEntitlementTransactions()` 传出。
   - [BillingStore.swift](../../../../ios/Sources/RemoteKit/Billing/BillingStore.swift) 在购买成功、恢复购买及 `Transaction.updates` 收到已验签交易时先调 `POST /v1/billing/appstore/sync`（旧服务端 404 或失败时平滑回退 `GET /v1/me`），并通过 `onEntitlement` 回调同步刷新 [AccountStore.swift](../../../../ios/Sources/RemoteKit/Account/AccountStore.swift) 的 `entitlement`。
   - [SubscriptionSection.swift](../../../../ios/App/Account/SubscriptionSection.swift) 展开且商品为空时自动重新拉取、把 `productsError` 纳入错误横幅并在空商品态提供 `Retry` 行。
3. **补齐现网与 ASC 运维状态**：将 ASC 生产/沙盒服务器通知 URL 切到 `https://account.chatwithai.icu/v1/billing/appstore/notification`；在 `dj` 部署新版 `account-go`、补齐 `0006_multi_host_vault.sql` 并在 `account.env` 开启 `APPSTORE_ALLOW_SANDBOX=1`；清理 [app-review-notes.md](../../../../docs/app-review-notes.md) 中与登录墙冲突的旧表述。

## Alternatives considered

- **仅等待 App Store Server Notifications V2 异步入账、不加客户端 `sync` 端点**：否决。审核与真实用户购买后立刻看设置页，若 S2S 通知延迟数秒或瞬时丢包，UI 会持续显示 `Free` 造成「扣款未生效」体验；复用同一条 X.509 JWS 验签链与 `subscription_watermarks` 门禁即可在零新增信任假设下实现即时生效。
- **在客户端本地直接信任 `Transaction.currentEntitlements` 渲染付费档位**：否决。违背 [account-and-subscription.md](../../../../docs/account-and-subscription.md) §5「权益由服务端裁决、客户端只显示结论」的契约，也会导致中继租约与多端状态分叉。
- **通过 `appAccountToken` 强拒所有无 token 交易而不做恢复兼容**：否决。若用户在系统设置或 App Store 订阅页直接发起订阅再回到 App 点恢复购买，交易可能不带 `appAccountToken`；在 `subscriptions` 表中确认该 `original_transaction_id` 未被其他账号占用后允许认领，既不越权也不破坏恢复路径。

## Consequences

- 购买与恢复购买在网络正常时单次往返即可把服务端与界面档位同步到 `Plus`/`Pro`，且不会覆写比它更新的 S2S 退款/撤销事件。
- 服务端启用 `APPSTORE_ALLOW_SANDBOX=1` 与 `0006_multi_host_vault.sql` 后，审核沙盒交易与多主机配对 vault 均不再触发 403/500。
- 仍依赖账号持有人在 ASC 商务页面补齐银行账户与 U.S. Form W-9 以将付费 App 协议转为「有效」，之后方可在真机完成端到端沙盒购买验收。
