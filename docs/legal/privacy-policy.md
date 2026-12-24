# Whale Privacy Policy / Whale 隐私政策

最后更新 / Last updated: 2026-11-18
生效日期 / Effective: 2026-10-23

中英两版同等有效；解释上如有冲突，以中文版为准。
Both language versions are equally authentic; the Chinese version governs in case of conflict.

---

## English

### 1. Who we are

Whale is published and operated by Haowei Hua (independent developer).
Privacy contact: {{CONTACT_EMAIL}}.

### 2. What we collect

| Data | Where it comes from | Why |
|---|---|---|
| Apple account identifier (`sub`) | Sign in with Apple | The account's primary key; there is no password |
| Email address, possibly an Apple private relay address | Sign in with Apple | Account recovery and operator-initiated contact |
| Display name, only if you chose to share it | Sign in with Apple | Shown in your own account screen |
| Subscription state: product, expiry, trial, original transaction | App Store / App Store Server API | Deciding which tier your account is entitled to |
| Pairing vault: one encrypted blob per host machine, plus its nonce and key id | This app | Restoring a pairing on your other devices |
| Device push tokens and delivery metadata: event type, session identifier, delivery timestamp | This app / paired host | Forwarded via account.chatwithai.icu to Apple's push notification service to deliver notifications; deleted when the account is deleted |

The pairing vault is encrypted on your device with a key that is stored in your iCloud Keychain and
never sent to us. We hold ciphertext we cannot read.

**We do not collect** session content, transcripts, prompts, model output, contacts, location, photos,
the advertising identifier, or anything this app sends to a host machine that you run yourself. The
app carries no analytics, advertising, or crash-reporting SDK.

### 3. We do not track you

`NSPrivacyTracking` is false in the app's privacy manifest. No data we hold is used for advertising
or shared with data brokers, and we do not sell personal information.

### 4. How we use it

To sign you in; to decide your subscription tier on the server (the app only displays the result);
to restore your pairing on another device of yours; to answer support requests; to detect abuse and
enforce rate limits; and to meet legal and accounting obligations.

### 5. Who we share it with

- **Apple** — Sign in with Apple, App Store billing, App Store Server Notifications, and Apple Push
  Notification service (APNs). Apple bills you directly; we never see your payment instrument.
- **Infrastructure providers** — our account and push-relay services run on dedicated cloud servers
  hosted in the United States.

We share data with nobody else, except where a valid legal request compels us. We do not sell data.

### 6. How long we keep it

- Account row, sessions, pairing vault: while the account exists. Deletion is immediate and hard.
- Purchase records: kept for as long as needed to reconcile with Apple's billing, with the link to
  you removed (`user_id` set to null) when you delete your account.
- Security and operational audit logs: retained for up to 90 days and then purged.

### 7. Deleting your account and your data

In the app: **Settings → Sign-in status → Delete account**. This hard-deletes the account row, every
session, and the pairing vault on our side. Purchase records survive in anonymised form, as
described above.

You can also ask us to delete by writing to {{CONTACT_EMAIL}}. We process email deletion requests
within 7 business days.

Deleting the account does not cancel an App Store subscription; cancel it in your App Store
subscription settings.

### 8. Your rights

You may request access to, correction of, or deletion of your data, and a machine-readable export, by
writing to {{CONTACT_EMAIL}}. If you are a California resident, you have the rights the CCPA grants,
including the right to know and the right to delete; we do not sell personal information and do not
discriminate for exercising these rights.

### 9. Children

Whale is not directed at children. We do not knowingly collect data from anyone under 13. If such
an account comes to our attention, we delete it.

### 10. Security

All traffic to the account service uses TLS. Session tokens are stored only as SHA-256 hashes, so a
database disclosure does not hand out working tokens. Pairing credentials are end-to-end encrypted
with a key that stays in your Keychain. No system is perfect, and we do not promise otherwise.

### 11. Changes

When this policy changes we update this page and the date above. Material changes are announced in
the app before they take effect.

### 12. Contact

Haowei Hua — {{CONTACT_EMAIL}}.

---

## 中文

### 1. 我们是谁

Whale 由独立开发者 Haowei Hua 发布与运营。隐私事务联系人：{{CONTACT_EMAIL}}。

### 2. 我们收集什么

| 数据 | 来源 | 用途 |
|---|---|---|
| Apple 账号标识符（`sub`） | Sign in with Apple | 账号主键；本服务没有密码 |
| 邮箱（可能是 Apple 的隐私转发地址） | Sign in with Apple | 账号找回与运营方联系你 |
| 显示名（仅在你选择共享时） | Sign in with Apple | 显示在你自己的账号页 |
| 订阅状态：产品、到期时间、是否试用、原始交易号 | App Store / App Store Server API | 裁决你的账号属于哪一档 |
| 配对 vault：每台宿主一条密文及其 nonce 与 key id | 本 App | 在你的另一台设备上恢复配对 |
| 设备推送令牌与通知投递元数据：事件类型、会话标识、投递时刻 | 本 App / 配对宿主 | 经 account.chatwithai.icu 转发给 Apple 的推送服务以投递通知；账号删除时这些登记一并删除 |

配对 vault 在你的设备上加密，密钥存在你的 iCloud 钥匙串里，从不发给我们。我们手上是解不开的密文。

**我们不收集**会话内容、对话记录、提示词、模型输出、通讯录、位置、照片、广告标识符，也不收集
本 App 发给你自己运行的宿主机器的任何内容。App 内没有分析、广告或崩溃上报 SDK。

### 3. 我们不追踪

App 的隐私清单里 `NSPrivacyTracking` 为 false。我们持有的数据不用于广告，不提供给数据中间商，
也不出售个人信息。

### 4. 我们如何使用

用于登录；在服务端裁决你的订阅档位（App 只显示结论）；在你的另一台设备上恢复配对；答复支持请求；
发现滥用并执行限流；以及履行法律与账务义务。

### 5. 我们与谁共享

- **Apple** —— Sign in with Apple、App Store 账单、App Store Server Notifications 与 Apple 推送通知服务
  （APNs）。Apple 直接向你收费，我们看不到你的支付工具。
- **基础设施服务商** —— 账号与推送中继服务运行在托管于美国的专用云服务器上。

除此之外不向任何第三方提供，除非有有效的法律要求强制我们提供。我们不出售数据。

### 6. 保留多久

- 账号行、会话、配对 vault：账号存在期间；删除是立即且硬性的。
- 购买流水：保留到与 Apple 账单对账所需的时间为止；你删除账号后，流水里的用户关联被置空
  （`user_id` 写 NULL），只留下匿名记录。
- 安全与运维审计日志：最多保留 90 天后自动清除。

### 7. 删除账号与数据

App 内：**设置 → 登录状态 → 删除账号**。这会在我们这边硬删账号行、全部会话与配对 vault。购买流水按
上一节所述以匿名形式保留。

你也可以写信到 {{CONTACT_EMAIL}} 要求删除，我们在 7 个工作日内处理邮件删除请求。

删除账号不会取消 App Store 订阅；订阅需要你在 App Store 的订阅设置里取消。

### 8. 你的权利

你可以写信到 {{CONTACT_EMAIL}} 要求访问、更正、删除你的数据，或要求一份机器可读的导出。若你是加州居民，
你享有 CCPA 赋予的权利，包括知情权与删除权；我们不出售个人信息，也不会因为你行使这些权利而区别对待。

### 9. 儿童

Whale 不面向儿童。我们不会在知情的情况下收集 13 岁以下用户的个人数据。一旦发现此类账号，我们将其删除。

### 10. 安全

到账号服务的全部流量走 TLS。会话令牌只以 SHA-256 哈希形式保存，数据库泄露也不会直接交出可用
令牌。配对凭据端到端加密，密钥留在你的钥匙串里。没有系统是完美的，我们也不这样承诺。

### 11. 变更

本政策变更时，我们更新本页与上方的日期。重大变更会在生效前于 App 内告知。

### 12. 联系

Haowei Hua —— {{CONTACT_EMAIL}}。
