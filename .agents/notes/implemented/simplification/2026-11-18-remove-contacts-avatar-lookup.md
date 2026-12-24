# Agent Note: 移除通讯录本地头像匹配，账号页统一画首字母圆盘

Status: implemented

## Problem

`1.0 (build 1)` 提审触发了 App Review Guideline 2.1（Information Needed）：审核员发函追问 App 是否将用户通讯录上传或存储到服务端，并要求在权限提示词中说明通讯录会被上传至服务端。

该权限来自此前在 [AccountSection.swift](../../../../ios/App/Account/AccountSection.swift) 中按账号邮箱读取本机 `CNContactStore` 联系人卡片照片用作默认头像的实现（参见 [2026-10-24-apple-signin-self-portrait-avatar.md](../feature/2026-10-24-apple-signin-self-portrait-avatar.md)）。Whale 作为宿主机遥控器并不具备通讯录业务场景；在本地按邮箱检索通讯录命中率本就受 Apple 私有中继邮箱限制，却会在账号页触发系统通讯录授权弹窗，并在审核中触发反爬通讯录审问。同时 `Info.plist` 中的 `NSCameraUsageDescription` 开发语言默认值误写了中文，与 `developmentLanguage: en` 的定位不一致。

## Decision

- **彻底移除 `Contacts` 框架依赖与本地通讯录头像匹配**：删除 `ContactsPortraitDirectory.swift`、`RemoteKit` 的 `SelfPortrait.swift` 与 `SelfPortraitTests.swift`，删除 [Info.plist](../../../../ios/App/Info.plist) 中的 `NSContactsUsageDescription` 与 [InfoPlist.strings](../../../../ios/App/zh-Hans.lproj/InfoPlist.strings) 中的对应条目，使新二进制完全不链接 `Contacts.framework`。
- **账号页统一渲染首字母圆盘**：[AccountSection.swift](../../../../ios/App/Account/AccountSection.swift) 直接渲染基于账号显示名或邮箱首字母的 `DS.Metric.avatar` 圆盘，不再触发系统通讯录授权，同时更新 [account-and-subscription.md](../../../../docs/account-and-subscription.md) 与被取代记录的交叉说明。
- **相机权限提示词按语言对齐**：[Info.plist](../../../../ios/App/Info.plist) 的 `NSCameraUsageDescription` 改为英文源句，[InfoPlist.strings](../../../../ios/App/zh-Hans.lproj/InfoPlist.strings) 保留为简体中文翻译（保留 `zh-Hans.lproj` 以维持 AppShortcuts 双语元数据抽取）。
- **同步对齐 3.1.2 付费墙展示名与构建号**：[SubscriptionSection.swift](../../../../ios/App/Account/SubscriptionSection.swift) 的订阅行标题优先取 `product?.displayName`（兜底 `"Whale \(tier.title)"`），显示为 `Whale Plus` / `Whale Pro`；三端 target 统一升至 `1.0.2 (5)`。

## Alternatives considered

- **保留 `CNContactStore` 读取并向审核员辩称仅限本地使用**：否决。审核来信明确要求在权限说明中写明「通讯录会被上传到服务器」，在远程终端工具无任何通讯录核心功能的背景下继续索要完整通讯录读取权限，既无必要且持续存在审核阻塞风险。
- **在服务端增加 `users.avatar` 字段并支持用户上传头像**：否决。仍会违背当前 [account-and-subscription.md](../../../../docs/account-and-subscription.md) 无头像存储的设计边界，且引入存储与审核面，不是处理本次 2.1 拒审的最小改动。

## Consequences

- `Remote` 包与 `Whale` App 二进制不再链接 `Contacts.framework`，`Info.plist` 仅声明 `NSCameraUsageDescription`。
- 所有用户（含已有通讯录卡片匹配的用户）账号页头像统一为首字母圆盘；后续若要回复 `1.0 (1)` 的审核问题，可明确回复「不上传、不存储」，并在 `1.0.2 (5)` 说明已彻底移除通讯录权限请求。
- 本记录取代 [2026-10-24-apple-signin-self-portrait-avatar.md](../feature/2026-10-24-apple-signin-self-portrait-avatar.md) 中的「客户端本地匹配通讯录卡片」决策，原记录中「Apple 凭据无头像与服务端不设 `avatar` 字段」的前提判断依然成立。
