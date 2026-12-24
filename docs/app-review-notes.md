# Whale — App Review notes / 审核说明

Status: 生效（v1.0）。这是提交审核时粘贴到 App Store Connect → App Review Information → Notes 的
正文，外加一段给内部用的中文摘要。文案按契约 docs/account-and-subscription.md §5、§7、§8 写定；
逐条与真机实现核对的动作在 [ASC 人工清单](asc-manual-checklist.md) 的「提交前核对」段。

法律文案：[隐私政策](legal/privacy-policy.md)、[服务条款](legal/terms-of-service.md)。

---

## English — paste this into "Notes"

### What Whale is

Whale is a remote control for a host machine the user runs on their own computer. The phone sends
prompts to a bridge process on that computer and shows what comes back; the app runs no model and no
compute of ours. The app requires an account, so every screen below is reachable after sign-in.

### Signing in

Sign in with Apple is the only sign-in method. There is no password, no test account, and no guest
mode — please use your own Apple ID, or a Sandbox Apple Account if you prefer to keep the two
separate. The identity token is verified by our account service at https://account.chatwithai.icu;
nothing else is asked for. You may choose "Hide My Email" — the relay address works the same way.

Push notifications are optional and serve solely as timely reminders for host events; they are not
a prerequisite or gate for any functionality.

After signing in you land on the sessions screen. With no host machine paired, it is empty and the
pairing sheet explains how to pair one. This is expected and not an error: pairing needs a computer
running our bridge, which is not something an App Review environment can be expected to set up. Every
reviewable flow below — sign-in, the paywall, purchase, restore, the legal pages, and account
deletion — works without a host.

The operator console used by our own staff lives at https://account.chatwithai.icu/admin and is not
part of the app; see "What is not part of the review path" below.

### Subscriptions and the free trial (sandbox)

Two auto-renewing subscriptions, both in the subscription group "Dev DSH Whale Tiers":

- Plus — dev.dsh.Whale.plus.monthly — US$2.99 per month, with a 7-day free trial once per Apple ID.
- Pro — dev.dsh.Whale.pro.monthly — US$9.99 per month, no trial.

Where to find them in the app: the Settings tab → Subscription row (tap to expand) shows your current
plan, Whale Plus and Whale Pro, Restore purchases, Manage subscription, and the Terms of Use (EULA)
and Privacy Policy links. Tapping a plan starts the StoreKit purchase sheet. "Restore purchases" is
in the same section and calls AppStore.sync() before re-reading the account from the server.

To test with sandbox pricing: create a Sandbox Apple Account in App Store Connect → Users and Access
→ Sandbox → Testers, then on the review device sign out of Media & Purchases (Settings → your name →
Media & Purchases → Sign Out) or enter the sandbox account under Settings → App Store → Sandbox
Account. The first purchase prompt asks for the sandbox account. Sandbox renewals run on a compressed
clock, so a "7 day" trial and a "1 month" period elapse in minutes — please do not read the timer as
a bug.

The tier shown in the app is decided by our server from the App Store transaction, not computed on
the device; the purchase is recognised through the appAccountToken our client sends with it. If a
purchase succeeds but the tier still reads Free, pull to refresh the Account screen — that re-reads
GET /v1/me.

### Deleting the account

Settings tab → Sign-in status → Delete account. It asks for confirmation, then calls DELETE /v1/account,
which hard-deletes the account row, every session and the pairing vault on the server, and signs the
device out. Purchase records survive only as anonymised rows (the user link is nulled) because
Apple's billing has to be reconciled; the Privacy Policy says this in section 6.

Deleting the account does not cancel the subscription; that is done in the App Store subscription
settings, as the Terms say.

### Legal pages

- Privacy Policy: https://account.chatwithai.icu/legal/privacy
- Terms of Service: https://account.chatwithai.icu/legal/terms

Both are public, require no sign-in, and are also reachable in the app from the Settings tab.

### What is not part of the review path

https://account.chatwithai.icu/admin is an internal operator console: it lists accounts, changes a
tier and suspends an account. It is not linked from the app, is not reachable from any app screen,
holds no user-facing feature, and is gated behind Cloudflare Access with an email one-time code. The
app works completely without it, so nothing needs to be reviewed there. The same host serves the two
legal pages, which are public.

### Data and tracking

The app collects no analytics, shows no ads, and does not track you across apps or websites. It
collects the Apple account identifier, the email Apple shares (possibly a relay address), the display
name if shared, the subscription state, and the encrypted pairing blob. The app ships a privacy
manifest declaring exactly that; the App Privacy answers in App Store Connect match the Privacy
Policy.

### Contacts and device permissions

Whale does not link Contacts.framework, includes no NSContactsUsageDescription key, and never accesses,
uploads, or stores users' contacts on any server. Camera access (NSCameraUsageDescription) is requested
only when the user chooses to scan a pairing QR code or take a photo to attach to a prompt.

### Contact

{{CONTACT_EMAIL}} (configured in App Store Connect Review Information). We answer within one business day.

---

## 中文摘要（内部用，不粘进 ASC）

- **是什么**：遥控自己电脑上的宿主桥；App 不自带算力，必须登录才能进主界面。
- **登录**：只有 Sign in with Apple，用自己的 Apple ID 或沙盒 Apple 账号；选「隐藏邮件」同样可用。
- **推送通知**：可选提醒，不是任何功能的门槛。
- **没配对主机时的空列表是正常的**：配对需要一台跑桥的电脑，审核环境不要求具备；签名、付费墙、
  购买、恢复购买、法律页、删除账号都不依赖主机。
- **订阅**：Plus 2.99 美元/月含 7 天试用（每个 Apple ID 一次），Pro 9.99 美元/月无试用，同属
  Dev DSH Whale Tiers。位置：设置 → 订阅（含 Whale Plus / Whale Pro、恢复购买、管理订阅与 EULA/隐私链接）。档位由服务端裁决，App 只显示结论。
- **沙盒**：ASC 建 Sandbox Tester，设备上在「媒体与购买项目」登出或填沙盒账号；沙盒的时间被压缩，
  7 天试用几分钟就走完，不是 bug。
- **删除账号**：设置 → 登录状态 → 删除账号；硬删账号行、会话与配对 vault，流水只留匿名记录。
- **权限**：不链接 Contacts、不申请通讯录权限；相机仅在扫描配对二维码或拍照附件时按需申请。
- **法律页**：/legal/privacy 与 /legal/terms 公开可访问，App 内也可点开。
- **管理页 /admin 不进审核路径**：内部运维控制台，App 内无入口，Cloudflare Access + 邮箱 OTP，
  不影响 App 任何功能。
