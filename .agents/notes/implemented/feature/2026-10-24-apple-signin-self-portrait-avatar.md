# Agent Note: Apple 登录取头像不可行与通讯录照片默认头像

Status: implemented

## Problem

App 需要在账号页展示默认头像，但 Sign in with Apple 无法获取用户头像。在 iPhoneOS27.1.sdk 的 AuthenticationServices 头文件中，`ASAuthorizationAppleIDCredential` 仅包含 `user`、`state`、`authorizedScopes`、`authorizationCode`、`identityToken`、`email`、`fullName`、`realUserStatus`、`userAgeRange`，并无任何头像属性；授权 scope 亦仅有 `fullName` 与 `email`（`Remote/App/Account/SignInView.swift:129`）。登录面板顶部的头像是 Apple 界面私有绘制，未回传给 App，SDK 亦无接口；iOS 的 Contacts 亦无「我的名片」API（`unifiedMeContactWithKeysToFetch` 标注 `NS_AVAILABLE(10_11, NA)` 仅限 macOS）。目前账号服务并无头像字段（`Server/go` 下 grep `avatar_url` 为 0 命中），需要确定默认头像的解析策略与系统边界。

## Decision

- **客户端本地匹配通讯录卡片**：客户端用账号邮箱在 `CNContactStore` 中检索联系人，取对应联系人卡片的照片作为默认头像，并在本机缓存，不上传服务端。
- **保留字母盘兜底**：若未授权通讯录、未匹配到卡片或卡片无照片，平滑回落到现有的首字母圆盘（`Remote/App/Account/AccountSection.swift:99-112`）。
- **服务端契约零改动**：服务端不增加存储端点与字段，`docs/account-and-subscription.md` 规格中故意不设 `avatar` 字段，保持客户端与服务端解耦，见 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md#3-身份与令牌)。

## Alternatives considered

- **截取 Apple 登录面板头像**：否决。需录屏权限，所得图片仅几十像素，且侵入系统私有界面，脆弱且有审核风险。
- **Gravatar 按邮箱哈希请求**：否决。Apple 登录广泛使用私有中继邮箱（`@privaterelay.appleid.com`），第三方永远无法命中，徒增无效网络请求。
- **服务端存图与上传**：否决。这属于「让用户设置头像」而非「登录时自动获取默认头像」，需在账号服务增加存储设施与上传端点，增加不必要的复杂度。
- **纯本地派生几何头像**：否决。虽零权限，但生成的抽象图案并非真人照片，体验并不优于现有的首字母圆盘。

## Consequences

- 首次匹配需要向用户申请一次通讯录读取权限弹窗；若用户拒绝则回落到首字母圆盘。
- 私有中继邮箱（`@privaterelay.appleid.com`）在本人名片中往往不存在，匹配命中率受限，必须保留首字母圆盘兜底。
- 头像仅缓存在本机，换机或重装需重新在本地解析，无跨设备同步。
- 契约文档 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md) 保持无 `avatar` 字段。
- **已由新决策取代（2026-11-18）**：客户端本地读取 `CNContactStore` 匹配头像的做法因 App Store 审核 Guideline 2.1 问题已整体移除，账号页统一回退为首字母圆盘；详见 [2026-11-18-remove-contacts-avatar-lookup.md](../simplification/2026-11-18-remove-contacts-avatar-lookup.md)。
