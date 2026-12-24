# App Store Connect 人工清单

Status: 生效。与 scripts/asc/create-subscriptions.mjs 配套：脚本能做的进脚本，脚本做不到的人在这里
逐项做。本文只写核对过官方参考与实际响应的部分，凭记忆的路径一律没写。

产品定义以契约 docs/account-and-subscription.md §5 为准：订阅组 Dev DSH Whale Tiers；Plus
dev.dsh.Whale.plus.monthly（2.99 美元/月 + 7 天免费试用）、Pro dev.dsh.Whale.pro.monthly（9.99 美元/月）。

---

## 0. 现状：骨架已建出，元数据还没落

2026-10-23 用真凭据跑过脚本，ASC 里已经有了这些对象（原始 GET 复核）：

    app            id 6826096982  name "Whale DSH"  bundleId dev.dsh.Whale  sku dev.dsh.Whale  locale en-US
    group          id 22506145    referenceName "Dev DSH Whale Tiers"   组本地化 0 条
    subscription   id 6826102933  dev.dsh.Whale.plus.monthly  level 2  state MISSING_METADATA
                   period null    localizations 0    prices 0    introductoryOffers 0
    subscription   id 6826097320  dev.dsh.Whale.pro.monthly   level 1  state MISSING_METADATA
                   period null    localizations 0    prices 0    introductoryOffers 0

两条订阅都是 MISSING_METADATA：组和产品壳子在了，周期、价格、本地化、试用都还没落。原因是**这把
App Store Connect API 密钥的角色不够**，下面四类写操作全部返回 403，原文如下（未删改）：

    POST /v1/subscriptionGroupLocalizations  -> 403 FORBIDDEN_ERROR
      This request is forbidden for security reasons - The API key in use does not allow this request
    POST /v1/subscriptionLocalizations       -> 403 FORBIDDEN_ERROR（同上原文）
    POST /v1/subscriptionPrices              -> 403 FORBIDDEN_ERROR（同上原文）
    POST /v1/subscriptionIntroductoryOffers  -> 403 FORBIDDEN_ERROR（同上原文）

另外发现**官方参考与实际接口不一致**，照参考写会 409。原文：

    POST /v1/subscriptions（带 groupLevel）         -> 409 ENTITY_ERROR.ATTRIBUTE.NOT_ALLOWED
      The attribute 'groupLevel' can not be included in a 'CREATE' operation
    POST /v1/subscriptions（带 familySharable）     -> 409（同上，属性名换成 'familySharable'）
    POST /v1/subscriptions（带 subscriptionPeriod） -> 409（同上，属性名换成 'subscriptionPeriod'）
    PATCH /v1/subscriptions/{id}（只带 subscriptionPeriod）-> 409 ENTITY_ERROR.ATTRIBUTE.NOT_ALLOWED
      The attribute 'subscriptionPeriod' can not be included in a 'CREATE' operation
    PATCH /v1/subscriptions/{id}（带 reviewNote）   -> 409（属性名换成 'reviewNote'）

也就是说：Create 只接受 name + productId，其余属性写不进去（PATCH 也被同样拒绝）。脚本据此改成
name+productId 建出来，再把其余交给网页。组内层级因此由创建顺序决定——Pro 先建拿到 level 1（组内
1 是最高档），Plus 拿 level 2，与契约的阶梯一致。

**要么在网页补齐下面 5 项，要么换一把角色更高的 API 密钥（Admin / App Manager）再跑一次脚本。**
脚本是幂等的：角色够了重新执行 --apply 就会把本地化、价格、试用补上；角色不够时加
--skip=group-localizations,subscription-localizations,subscription-details,prices,introductory-offers
避免重复发送已经被拒的请求。

---

## 1. App Store Connect API 能做什么（参考 + 实测）

| 对象 | 端点 | 参考说 | 实测 |
|---|---|---|---|
| App 记录 | —— | 只有 PATCH /v1/apps/{id}，不能创建 | 一致（网页建，id 6826096982） |
| 订阅组 | POST /v1/subscriptionGroups | 支持 | 建出 id 22506145 |
| 订阅 | POST /v1/subscriptions | 支持 groupLevel/familySharable/subscriptionPeriod/reviewNote | 只接受 name + productId；其余属性 409 |
| 订阅价格 | POST /v1/subscriptionPrices | 支持 | 403（密钥角色） |
| 首期优惠（试用） | POST /v1/subscriptionIntroductoryOffers | 支持 | 403（密钥角色） |
| 订阅组本地化 | POST /v1/subscriptionGroupLocalizations | 支持 | 403（密钥角色） |
| 订阅本地化 | POST /v1/subscriptionLocalizations | 支持 | 403（密钥角色） |
| 价格点查询 | GET /v1/subscriptions/{id}/pricePoints?filter[territory]=USA | 支持 | 200，可读 |
| 订阅审核截图 | POST /v1/subscriptionAppStoreReviewScreenshots | 有端点，需先传资产 | 未做 |
| 沙盒测试账号 | GET /v2/sandboxTesters | 只有读/改，没有创建 | 必须网页建 |
| Server Notifications 地址 | —— | 无对应资源 | 必须网页配 |

官方链接（逐条 curl 过，均 200）：
- https://developer.apple.com/documentation/appstoreconnectapi/apps
- https://developer.apple.com/documentation/appstoreconnectapi/post-v1-subscriptiongroups
- https://developer.apple.com/documentation/appstoreconnectapi/post-v1-subscriptions
- https://developer.apple.com/documentation/appstoreconnectapi/get-v1-subscriptions-_id_-pricepoints
- https://developer.apple.com/documentation/appstoreconnectapi/post-v1-subscriptionprices
- https://developer.apple.com/documentation/appstoreconnectapi/post-v1-subscriptionintroductoryoffers
- https://developer.apple.com/documentation/appstoreconnectapi/subscriptionofferduration
- https://developer.apple.com/documentation/appstoreconnectapi/post-v1-subscriptionlocalizations
- https://developer.apple.com/documentation/appstoreconnectapi/post-v1-subscriptiongrouplocalizations
- https://developer.apple.com/documentation/appstoreconnectapi/post-v1-subscriptionappstorereviewscreenshots
- https://developer.apple.com/documentation/appstoreconnectapi/get-v2-sandboxtesters
- https://developer.apple.com/documentation/appstoreservernotifications/enabling-app-store-server-notifications

---

## 2. 必须人工在网页做的

顺序即建议执行顺序。

1. **补齐两条订阅的元数据**（My Apps → Whale DSH → 订阅）：
   a. 每个订阅把订阅周期设为 1 个月（这是 MISSING_METADATA 的第一块）。
   b. 每个订阅填 en-US 与 zh-Hans 两条本地化：显示名 Plus 用 Whale Plus、Pro 用 Whale Pro；说明按
      契约 §5 写清周期、价格、试用规则。
   c. 每个订阅设价格：USA 2.99 / 9.99；其它地区看自动换汇。
   d. Plus 加首期优惠：7 天免费试用（FREE_TRIAL，1 周，1 个周期），Pro 不加。
   e. 订阅组 Dev DSH Whale Tiers（id 22506145）补 en-US 与 zh-Hans 组本地化。
   验收：两条订阅状态不再是 MISSING_METADATA，组与订阅本地化各 2 条、价格各 1 条、Plus 有 1 条
   首期优惠。
2. **App 的用户访问设置**（App 信息 → 用户访问权限）：建 App 时 ASC 报过「无法保存你的用户访问权限
   设置」，当前该 App 是「全部用户可访问」。按需要改成限定用户组并确认保存成功。验收：页面回显的
   访问范围是你要的那一档，不再是默认全开。
3. **开发者后台 Identifiers**（Certificates, Identifiers & Profiles → Identifiers）：复核 App ID
   dev.dsh.Whale 上 Sign in with Apple 已开，App Group group.dev.dsh.Whale 已注册并挂到三个 App ID。
   实测三个 profile 都已带 applesignin 与 app group，这一条属于复核。
4. **付费应用协议、银行与税务**（Business）。验收：协议状态 Active、税务表通过；否则订阅上不了架。
5. **App 内购买项目密钥**（Users and Access → Integrations → In-App Purchase keys）：
   **这条与服务端主动查订阅状态有关，与建产品用的 App Store Connect API 密钥不是同一把。**
   建产品的脚本跑在 App Store Connect API 上；服务端要调 App Store Server API 查订阅、验交易，用的是
   In-App Purchase 密钥。三样东西配成服务端的 secret：APPSTORE_IAP_KEY_ID、APPSTORE_ISSUER_ID、
   APPSTORE_PRIVATE_KEY（.p8 的内容，不要入库）。验收：服务端能用自己的 key 换到 App Store
   Server API 的 token，且不依赖建产品那把 key。
6. **订阅审核截图**（订阅 → App Store 审核截图）：截「设置 → 账号」那屏，要能看见档位与真实价格。
   拿得到真实价格的只有 Xcode 的 Run action（scheme 的 LaunchAction 已配 Remote.storekit）：Run 到
   Duo 或真机，启动参数加 -WhaleSignedIn 1 -WhaleTab settings，然后截订阅段。
   xcodebuild test 这条自动化路走不通，别再试：2026-10-23 做过两次实验，用 WhaleStoreKit.xctestplan
   把 storeKitConfigurationFileReference 指向 Remote.storekit（identifier 分别写 ../../Remote.storekit
   与 Remote.storekit），两次 xcodebuild 都接受了 -testPlan、用例照跑，但 StoreKit 一个产品都没给，
   订阅段读作 "Not available in this store"，日志里也没有任何一处提到 Remote.storekit。实验已完整
   回滚（testplan 与用例删除、project.yml 复原、重新 generate）。
7. **App Store Server Notifications V2**（App 信息 → App Store 服务器通知）：URL 填
   <https://account.chatwithai.icu/v1/billing/appstore/notification>，版本 V2，环境先 Sandbox。
8. **App 隐私问卷**（App 隐私）：按 Remote/App/PrivacyInfo.xcprivacy 填——邮箱地址与购买历史两类，
   均与身份关联、均不用于追踪、用途只有 App 功能。
9. **年龄分级、主类目、审核联系方式**（App 信息）。审核联系邮箱用一个真实可收信的地址，就是法律
   文案里 {{CONTACT_EMAIL}} 那个（见 docs/legal/README.md）。
10. **Sandbox Tester**（Users and Access → Sandbox → Testers）：建一个专用邮箱的测试账号，密码与
    邮箱不得与真实 Apple ID 相同。
11. **构建与提交**（Xcode 或 Transporter）：上传后用内部 TestFlight 跑一遍审核说明里的流程。

---

## 3. 提交前核对（本文与真机实现对齐）

这些是文案与实现可能漂移的点，提交前逐条在真机上点一遍，不一致就改文案或改实现：

- 删除账号的入口文案是否就是「设置 → 账号 → 删除账号」；删除后是否真的回到登录墙。
- 订阅页是否有「恢复购买」与「管理订阅」两个入口，且恢复购买走 AppStore.sync()。
- 法律页两个 URL 在未登录状态下也能从 App 内打开，且页面上不出现 {{CONTACT_EMAIL}} 字面量。
- Sign in with Apple 的真机端到端（契约 §9 已列为未证明项；本机自动化点不了系统登录面板）。
- 审核说明里「没有宿主也能走完的流程」这一段，逐条点：登录、付费墙、购买、恢复购买、法律页、
  删除账号。

---

## 4. 已知缺口与审核风险

- **契约 §9 的未证明项仍是未证明项**：Sign in with Apple 端到端、iCloud 钥匙串跨设备同步、App
  Store Server Notifications 的真实投递。
- **产品现在还不能卖**：两条订阅 MISSING_METADATA、没有价格、没有本地化、Plus 没有试用。第 2 节
  第 1 条做完之前，提交审核会被「缺少元数据」挡住。
- **App 的核心功能依赖用户自建宿主**。审核时若坚持要看到会话界面，只能靠审核说明里的解释；如果被
  追问，建议补一段 30 秒录屏：本机起桥、手机配对、发一轮对话。
- **免费试用的判定在服务端与 StoreKit，不在客户端**。沙盒里时间被压缩，别把它当 bug 修。
- **管理页 /admin 不进审核路径**，理由写在 docs/app-review-notes.md 里；如果审核员主动问起，照那段答。

## 5. 2026-10-23 实测的三条外部阻塞

- **付费 App 协议需要双重认证**：在「商务 → 协议」点「查看并同意条款」，勾选条款后点「同意」会弹出
  `Two-Factor Authentication Required`（验证码发到账号持有人设备）。**agent 做不了这一步**，必须账号
  持有人本人在场输入验证码。
- **银行账户与税务表未填**：同一页显示「若要接收 Apple 付款，必须添加银行账户」与
  `U.S. Form W-9 — 缺少税务信息`。这两项要真实主体与银行资料，只能由账号持有人填。
- **交易商状态（DSA）未申报**：用户当前选择「暂不分发欧盟」，未填；若将来要分发欧盟，必须先补这一项。

开发者协议那一层（《Apple Developer Program License Agreement》）已于 2026-10-23 接受，ASC 首页那条
「许可协议已更新」的横幅已消失。
---

## 6. A 组四项的待填字段（2026-10-23 收口轮）

本轮取证条件先说清楚：**没有 ASC 登录态**。自动化浏览器打开 <https://appstoreconnect.apple.com/> 落
`https://appstoreconnect.apple.com/login`，页面快照里只有 `iframe "登录你的 Apple 账户"` 与页脚。
所以下面四类页面**在本轮一次都没被打开**，我也没有碰登录表单、没有提交任何双重认证、银行或税务信息。

因此这张表分两栏：左栏是**已实测到的缺口**（出自本文第 5 节 2026-10-23 的原文回显），右栏是**进页面后
要核的字段**——后者一律是待页面回显确认，不得当成已核对。

| 项 | ASC 路径 | 已实测缺口（原文） | 进页面后要核的字段 | 谁做 |
|---|---|---|---|---|
| A1 付费 App 协议 | 商务 → 协议 → 付费 App 那一行 → 查看并同意条款 | 勾选条款后点「同意」弹 `Two-Factor Authentication Required`，验证码发到账号持有人设备 | 协议行状态（Active / 待接受）、条款版本号、双重认证验证码 | 账号持有人本人 |
| A2 银行账户 + 税务 | 商务 → 协议 → 付费 App 那一行 → 添加银行账户 / 税务表 | 「若要接收 Apple 付款，必须添加银行账户」；`U.S. Form W-9 — 缺少税务信息` | 付款账户（银行所在国家、账户持有人、账户与路由号、账户类型、银行地址）；W-9（纳税人姓名、纳税人识别号、地址、签署）；两条是否各自回显已通过 | 账号持有人本人 |
| A3 交易商状态（DSA） | 商务 → 交易商合规信息 | 当前选择「暂不分发欧盟」，未申报 | 是否向欧盟分发、交易商身份声明、主体名称与地址、联系方式 | 账号持有人本人 |
| A4 App 用户访问权限 | 我的 App → Whale DSH（id 6826096982）→ App 信息 → 用户访问权限 | 建 App 时 ASC 报「无法保存你的用户访问权限设置」，当前「全部用户可访问」 | 访问范围档位、限定用户组的具体成员、保存后回显是否真的改了 | 账号持有人本人 |

三条边界写在这里，免得下一轮又踩：

- **agent 做到「打开页面 + 列出待填字段」为止。** 双重认证验证码、银行账户、税号与签署一律由账号持有人
  本人输入；这几项没有自动化路径，也不需要 agent 去试。
- **A4 不是资料问题，是 ASC 的保存缺陷。** 它需要的是在页面里重试并确认回显变了，不是填字段。
- **A1 与 A2 是两条订阅上架的硬前置**：契约 §5 里那两条订阅目前仍是 `MISSING_METADATA`，A1/A2 不齐之前
  它们不能被「添加以供审核」，也就意味着真机 StoreKit 拿不到产品——B 组第 5 项的真实阻塞在这里，不在
  客户端。

要把这一组真正做完，只有一条路：账号持有人在自动化浏览器的那个标签页里自行登录 ASC（登录与双重认证
都是本人的动作）。登录完成后 A1–A4 的页面就能被只读打开，右栏那些「待页面回显确认」的字段随即变成已
核对；在此之前它们只能保持未证明。

---

## 7. 2026-11-18 拒审复核收口（非欧盟、非中国大陆发行 + 3.1.2 EULA + 1.0.2 build 5）

2026-11-11 审核（`Submission ID: 8775c421-f5e1-4260-922a-919129cfa335`）审的是 `1.0 (build 1)`，被拒两条：
`3.1.2`（订阅缺可用 EULA 链接）与 `2.1`（通讯录权限审问）。本轮网页端收口动作固定为：

1. **不在欧盟 27 国与中国大陆上架**（API key `4FQV49M9S9` 对 App 与订阅销售范围接口均返回 `403 FORBIDDEN_ERROR`，只能网页改）：
   - 「定价与销售范围 → App 销售范围」取消勾选**中国大陆（China mainland）**以及全部 **27 个欧盟成员国**（保持 `暂不分发欧盟`，无需补 DSA 交易商申报，亦不触发中国大陆 App ICP 备案要求）。
   - 「订阅 → Whale Plus / Whale Pro → 销售范围」同样取消勾选**中国大陆（China mainland）**与全部 27 个欧盟成员国（注意两款订阅当前 `availableInNewTerritories` 为 `true`）。
   - App 与法务页继续保留 `zh-Hans` 简体中文支持，供中国大陆以外地区（如美国、香港、澳门、台湾、新加坡等）的简体中文用户使用。
2. **版本与构建对齐**：在被拒版本页将版本号改为 `1.0.2`，将构建由 `build 1` 换挂为 `1.0.2 (build 5)`（已彻底移除 `Contacts.framework` 与 `NSContactsUsageDescription`，并在订阅页自带 `Terms of Use (EULA)` 与 `Privacy Policy` 链接），并在 TestFlight/版本页面完成构建出口合规（无非豁免加密）。
3. **3.1.2 EULA 元数据复核**：确认每个本地化（当前 `en-US`；若新增 `zh-Hans` 同步附上）的 App 描述包含 `Terms of Use (EULA): https://www.apple.com/legal/internet-services/itunes/dev/stdeula/` 与 `Privacy Policy: https://account.chatwithai.icu/legal/privacy`，并在「App 信息 → 许可协议」确认使用标准 EULA 或填入公开可用条款页 `https://account.chatwithai.icu/legal/terms`。

---

## 8. 2026-12-18 拒审复核收口（2.1(b) 付费 App 协议阻塞 + 2.1 真机 Demo 视频）

2026-12-17 审核（`Submission ID: 8775c421-f5e1-4260-922a-919129cfa335`，设备 iPad Air 11-inch M3 / iPadOS 27.3，版本 `1.0.2 (5)`）被拒两条：

1. **Guideline 2.1(b) — 订阅报错**：Apple 附带截图 `Screenshot-1217-094114.png` 显示 Whale Plus / Whale Pro 均为 `Not available in this region` 且按钮置灰；App Store Server API 沙盒 `notifications/history` 近 7 天为 0 条。
   - **已证实根因**：ASC「商务」页显示 `付费 App 协议` 为 **`等待用户信息`**（银行账户为空、`U.S. Form W-9` 为「缺少税务信息」）。即使在真机 iPhone 17 上登录新建的美国区沙盒测试员（`haowei.hua05+sandbox1@outlook.com`，`territory: USA`），实测仍打出 `BILLING loaded 0 StoreKit product(s)`。
2. **Guideline 2.1 — 真机 Demo 视频**：Apple 附带截图 `Screenshot-1217-094329.png` 显示未配对时 Sessions 页为 `Not connected`，要求提供物理 iOS 真机运行 `1.0.2` 的演示视频链接（写入 App Review Information → Notes 并回复消息）。

### 本轮已完成（2026-12-18）

- **ASC 服务器通知 V2 URL**：生产与沙盒均已从旧域名 `account.dsh-market.com` 改为 `https://account.chatwithai.icu/v1/billing/appstore/notification`（API 复核通过）。
- **ASC 沙盒测试员**：已创建美国区测试账户 `haowei.hua05+sandbox1@outlook.com`（5 分钟续订）并在 iPhone 17 登录（密码不入库）。
- **线上 `dj` 服务端**：部署包含 `POST /v1/billing/appstore/sync` 的新版 `account-go`，补齐并执行 `0006_multi_host_vault.sql`（消除审核员登录后 `/v1/pairing/vaults` 500 报错），在 `account.env` 开启 `APPSTORE_ALLOW_SANDBOX=1`；真机 iPhone 17 已实测 `VAULT adopted the pairing saved on the account`。
- **客户端 StoreKit 修复**（见 [2026-12-18-iap-sync-and-ipad-storekit-confirm.md](../.agents/notes/implemented/bug-fix/2026-12-18-iap-sync-and-ipad-storekit-confirm.md)）：`product.purchase(confirmIn: scene, options:)` 场景锚定、缓存商品、成交/恢复即时回传 JWS、同步刷新 `account.entitlement`、空商品自动/手动重试。

### 剩余待办（走方案 B：带订阅提审，待协议生效后执行）

1. **账号持有人（Haowei Hua）在 ASC「商务」页补全两项**：添加美国银行账户 + 提交 `U.S. Form W-9`，直至 `付费 App 协议` 状态由 `等待用户信息` 变为 **`有效`**（欧盟 DSA 横幅保持不填，因不上架欧盟）。
2. **真机 iPhone 17 沙盒验单**：协议生效后用已登录的 `haowei.hua05+sandbox1@outlook.com` 实测 `BILLING loaded 2 StoreKit product(s)`、完成一次沙盒订阅并确认 `POST /v1/billing/appstore/sync` 即时切档与恢复购买正常。
3. **录制并托管物理真机 Demo 视频**：在物理 iPhone 17 连 `local1` 真实宿主录 60–90 秒（Sign in with Apple → 相机权限与扫码配对 → 推送权限 → 会话发 prompt 与流式回显 → Tasks / Squads → 设置页沙盒订阅、恢复购买、管理订阅与 EULA/隐私链接 → 删除账号确认框），托管至公网直链（如 `https://account.chatwithai.icu/review/whale-1.0.2-demo.mp4`）。
4. **升至 `1.0.2 (6)` 上传并重提**：同步升级三端 target build 号至 `6`、归档上传至 ASC、挂载到 `1.0.2` 版本、顺手清理 `en-US` 描述里与强制登录墙冲突的 `works signed out` 旧句、在 Review Notes 附上视频链接并回复审核消息。


