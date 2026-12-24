# Agent Note: 把账号订阅这条线的剩余交付项收到「只剩人工动作」

Status: implemented

## Problem

卡片 `4b4f202d`（Whale 账号订阅：剩余交付项收口）把剩下的活按「谁能做」分成三组：A 组只有账号持有人能做，
B 组要真机或真 Apple ID，C 组是工程缺口。这一轮要把能自动推进的部分推到底，并让每一项的证据都落到可复核
的原话上，而不是再留一句「待人工」。

开工时的两条已知条件改变了做法：

1. 自动化浏览器打开 App Store Connect 落在 `/login`——拿不到账号持有人的登录态，A 组四类页面一个都打不开。
2. 卡片引用的证据图 `Remote/build/asc-review/subscription-priced.png` 已经不在盘上（`build/` 不入库）。

## Decision

**1. A 组只交「待填字段」，不假装打开过页面。** 表格写进 `docs/asc-manual-checklist.md` §6，左右两栏分开：
左栏是 2026-10-23 实测到的原文回显，右栏是「进页面后要核的字段」，后者一律标注待页面回显确认。放弃
「照 Apple 文档把字段名写全」——那些字段名没有一个被这一次的页面证明过，写上去就是把记忆当证据。

**2. B 组推到「只剩一次人工点击」为止，并写清是哪一次。** B5 真机取证到购买确认之前；B6 用无效载荷证明
端点与三条错误分支都在线；B7 把 401 的成因从「密钥不通」推进到「缺团队级 Issuer ID」；B8 用设备清单证明
第二台真机不存在。放弃「想办法绕过人工确认」——双重认证、银行、税号、Face ID 都是账号持有人本人的动作。

**3. C9 的 74 必须自己跑一遍再下结论。** 子 agent 那次 74 其实是 SwiftPM 清单缓存被文件沙箱挡住时
xcodebuild 自己的退出码，一个字节都没上设备，与题面的 runner 74 不是一回事。放宽一次权限重跑，拿到的是
`WhaleUITests-Runner (13545) encountered an error (Early unexpected exit ... exited with code 74 before
establishing connection.)` + `** TEST FAILED **`。

**4. C12 的截图改在真机上拍，不再依赖 Duo 的 XCUITest 通道。** 本轮那条用例在 Duo 上失败于
`Failed to get matching snapshots: Error getting main window kAXErrorServerNotFound`，而它前面
「Wait for dev.dsh.Whale to idle」花了 70 秒。同一份源码装到 iPhone 17 上，用同样的 DEBUG 夹具参数
（`-WhaleSignedIn 1 -WhaleBillingFixture 1 -WhaleTab settings`）一次就进到设置页：402pt 屏一屏内同时
看得见 Plus 的 `7-day free trial · $2.99/mo`、Pro 的 `$9.99/mo`、`Restore purchase`、`Manage subscription`，
以及上方压成一行折叠行的 vault 提示。这比 Duo 的 466pt 更窄，是更强的窄屏证据。

## Alternatives considered

- **用 Duo 复跑直到 XCUITest 通过。** 失败点是 AX 服务取不到主窗口，不是断言；重跑只是在赌启动时机，
  而且真机一次就成，没有理由继续赌。
- **改动 `-WhaleTab` 的解析去让 Duo 停在设置页。** 它在真机上有效，在 Duo 上不生效的成因没查清；
  为一个截图去改启动参数解析，代价与收益不成比例。
- **把 A 组四项写成完整字段清单。** 见 Decision 1：没有页面回显的字段名不算证据。

## Consequences

- 契约 §9「未证明项」按实测重写：Sign in with Apple 真机端到端与通知端点在场两条移出未证明；剩下的四条
  各自写清卡在哪一步（Issuer ID / 第二台真机 / ASC 元数据 / DTX 通道）。
- `docs/asc-manual-checklist.md` §6 成了 A 组的唯一落点：登录后把右栏逐项打勾即可，不用再重读卡片。
- 本轮没有一行 App 源码改动；两个提交都只动文档。

## 未证明（不得当成已证明）

- **A 组四类页面本轮一次都没打开**：登录墙挡在 `/login`。§6 右栏的字段名全部未经页面核对。
- **B7 的 401 仍无法区分成因**：用盘上 `SubscriptionKey_36X8P7SJW5.p8` 现签 JWT（伪造 `iss`）打同一端点
  同样得 `401 Unauthenticated`，Apple 的这一次样本里没有任何字段区分 kid 错、iss 错还是签名错。
  缺的是团队级 Issuer ID，本机 `~/.config/dsh/asc`、shell 历史与仓库里都没有。
- **B6 的真实投递**：生产 `appstore_events` 至今一行都没读到（本机 `cf` 未登录），「0 条通知」没有被证到。
- **C9 的成因**：已排除设备可达、App 签名可装、无设备版 `.xctestrun` 三条；剩下的岔口（DTX 通道 vs runner
  引导/签名）仍无判据。
- **C12 截图的商品数据来自 DEBUG 计费夹具**，不是一次真实 StoreKit 交易；它证明的是布局，不是交易链路。

## 顺带发现的既有缺陷（未改，留给下一轮）

订阅段的区块头把两件事压在同一行同一权重上：`Subscription` 左侧标题，右侧 `No subscription` 与 `Unknown`
之间只有一个空格，既没有分隔也没有层级（`SubscriptionSection.swift:99` 的 `Text("Unknown")` 与 `:127` 的
`Text("No subscription")`）。`Unknown` 是机器词直接上了屏。改法要定文案（是只留「No subscription」，还是
把「尚未读到订阅状态」表达成人话），属于产品口吻，本轮不动。