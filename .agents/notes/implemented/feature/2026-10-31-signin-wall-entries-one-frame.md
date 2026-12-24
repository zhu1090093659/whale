# Agent Note: The sign-in wall's two entries share one frame

Status: implemented

## Problem

登录墙只有一块内容，却把 17pt 的 `.headline` 标题压在 17pt 的 `.body` 正文上：一屏全是 17pt 字，
没有任何字号落差，标题读起来只是第二行加粗的话。两个入口又是两套 chrome —— Apple 由系统画
（圆角 8、17pt 半粗、内容居中），GitHub 由 `DSActionButton` 画（`DS.Radius.card` 14、`l2` 13pt、
贴左缘）；同一个角色（"用一种方式登录"）被画成两个形状，中间还隔着 16pt，读成两块不相干的东西。
整屏也没有任何法律披露。

## Decision

- **一屏三档字号**：标题改用 `DS.Typography.sectionTitle`（`title3` 20pt 半粗，语义就是"一个根屏自己的
  名字"），说明保持 `l1`（17pt），披露行 `l3`（12pt）。`Try again` 与忙碌行跟着收进这三档，不再另开
  13pt 与 12pt 两档。
- **一对入口一个框**：新增 `DS.Radius.control = 8`，登录入口共用。Apple 仍是系统
  `SignInWithAppleButton`，只允许 `frame(height: DS.Metric.tapTarget)` 与 `clipShape`（裁角），不重画；
  GitHub 走 `DSActionButton` 的四个新增可选参数——`titleFont: .l1Title`、`trackRadius: .control`、
  `faceAlignment: .center`、`iconSize: DS.Metric.iconGlyph`（17）——两者同高 44、同角 8、同字号、内容
  都居中。四个参数都有默认值，默认值与改前写死的值逐一相同，49 个既有调用点零变化。
- **间距节奏**：标题↔说明 8、说明块↔入口组 24、两键之间 8、入口组↔披露行 16；失败条仍插在说明块
  与入口组之间（`xl`），忙碌行与 `Try again` 排在入口组之后（`l`），出现时不推动入口按钮。
- **垂直位置**：内容比视口矮时在视口里居中（`onGeometryChange` 量一次高度，`.frame(minHeight:alignment: .center)` 兜住），
  高于视口时 `minHeight` 不生效、照常从顶部滚；上下内边距都取 `DS.Space.xxl`，不对称会让整块偏下。
  改前内容贴顶，条款行底部到屏幕底还有 518pt。
- **披露行**：`Text(AttributedString)` 内联两个 `.link`（`AccountAPI.termsOfServiceURL` /
  `privacyPolicyURL`），`l3`、`tertiaryLabel`、`.tint(DSColor.accentText)`。字取 `accentText`
  而不是 `accent`：后者在 canvas 上 4.04:1，正文字号不过 AA，前者 4.82:1。
- **`-WhaleSignedOut 1`（DEBUG）**：登录墙只在没有 session 时出现，拍它的改前改后得先让设备登出。
  走 `AppModel.signOut()` 而不是只清 Keychain，缓存与配对凭据的去留才和人点 Sign Out 一致；它不需要
  链路，所以排在 `Automation.run` 的 guard 之前。

## Alternatives considered

- **让 GitHub 保持 `DS.Radius.card`（14）**：否决。同一角色两个形状，中间隔着 8pt，读成两块；Apple 的
  圆角不可改，所以只能是 GitHub 跟随。
- **手画一个自己的 Apple 按钮**：否决。审核要求用系统控件，HIG 不许改它的字与标记
  （[账号登录与订阅](../../../../.agents/notes/implemented/feature/2026-10-23-account-login-subscription-vault.md) §8.1）。
- **把披露做成两行 `DSListRow` Link**：否决。那样它与设置屏的 About 组同形，会跟上面两个入口抢重量，
  把登录墙读成设置页的一节。
- **把这一屏翻成中文**：否决。与 2026-10-23 记录的「本轮保持英文外壳、本地化单独排期」相反；只翻一屏
  只是把混排从屏内搬到屏间。
- **给 `DS.Typography` 加更大的字号档**（`title`/`largeTitle`）：否决。`sectionTitle` 的语义已经就是
  「一个根屏自己的名字」，加档等于新增视觉语言，而本轮的前提是保留现有令牌。

## Consequences

- 真机实测（iPhone 17，402pt，@3x，`-WhaleSignedOut 1` 拍）：两键同为 48..1157px、高 132px = 44pt、
  上缘内缩 24px = 8pt；标题字形 57px ≈ 19pt；说明→Apple 74px = 24.7pt、Apple→GitHub 26px = 8.7pt、
  GitHub→披露行由文字行高承担；披露行折两行。
- 未证明：深色外观；Dynamic Type 大字号下两键会不等高（Apple 固定 44 不再长，GitHub 的 `minHeight`
  会）；披露行链接的点击与 VoiceOver 读法；Apple 按钮被裁角后在其它外观下是否稳定。
- 已知取舍仍在：Apple 按钮跟随 app 语言显示中文（`knownRegions` 含 `zh-Hans`），这一屏其余是英文。
  `.environment(\.locale, Locale(identifier: "en"))` 被真机实测证伪（2026-10-31，iPhone 17：按钮仍显示
  「通过 Apple 登录」）——系统控件按 bundle 的本地化画字，不读 SwiftUI 的 locale 环境。要它说英文只有
  一条路：让本 build 不再声明中文（Info.plist 的 `CFBundleLocalizations` 或 `zh-Hans.lproj`），代价是
  中文的联系人权限描述与 Siri 中文短语一起失效。2026-10-31 由用户拍定：不走这条路，接受这一屏的
  混排，把本地化留在整体排期里。
- 内容块仍在顶部对齐，条款行底部到屏幕底 518pt；垂直分布未在本轮决定。
- `-WhaleSignedOut` 会在服务端吊销 session 并删除推送登记，之后必须重新登录；它不是只清本地缓存。