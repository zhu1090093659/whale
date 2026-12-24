# Agent Note: Server 组照 Storage 的折叠契约收成一行

Status: implemented

## Problem

设置页静止首屏上，Server 组末尾那颗 Save addresses 和它下面那段说明被底部 tab 胶囊压住 44pt。上一轮的结论是这
不是内边距问题：容器已经按胶囊高度预留了滚动留白（`DS.Metric.tabBarClearance` = 49pt 胶囊 + 13pt 间隙，真机量
到胶囊顶边距安全区 49.0pt），压在按钮上的是「九组设置折在 Server 组末尾」这个事实本身。用户据此拍板方案 (b)：
把 Server 组按本仓 Storage 组已有的折叠契约收成一行，点开才编辑。

## Decision

- **复用 `DSListFold`，不新造折叠**：与订阅段、存储段同一件组件、同一支 `DSFoldChevron`、同一条
  `DS.Motion.stateChange(reduceMotion:)`。折叠行标题 `Server`，副标题是两个主机名的一行，把手是
  `settings-service`；两个字段、`settings-service-error`、`settings-service-save` 三个既有把手的 id 与位置都不变。
- **折叠态不记忆**：存储段与订阅段都是屏幕上的 `@State`（`showsStorage`/`showsPlans`），不落 `UserDefaults`。
  照它做，本组也不记忆：点开才是编辑，下次启动回到一行。
- **节头让位给行标题**：`Server` 只印一次，折叠行自己承担组的名字。节头和行标题并列只在行把词收窄时成立
  （`Connection` 对 `Connection & diagnostics`）；两个词完全相同时是同一枚标签印两遍，与
  [分组列表那一次的「档位只印一次」](2026-10-27-settings-grouped-list-redesign.md)是同一条原则。
- **摘要只印主机名**：`ServiceAddresses.hostLine` 给出 `account.chatwithai.icu · hub.chatwithai.icu`。两侧 scheme
  都是 https，脚注已经写明「bare https origin, with no path」，行上再印一遍协议只是噪声。
- **折叠规则落在 `ServiceAddressDraft`（RemoteKit），不留在视图的四个 `@State` 里**：到达时折叠、保存成功后折回并
  换摘要、校验失败保持展开并把 `LocalizedError` 的句子留在字段下方。屏幕只画这个值，所以「错误不会被折回去藏起
  来」是一条测试能断言的规则（`ServiceAddressFoldTests`），而不是只有截图能看的现象——与 `TranscriptItem.isExpanded`
  同一条理由。
- **写入路径不变**：保存仍然调 `AppModel.saveServiceAddresses`，换账号服务址仍然丢会话、重建 transport、清旧账号
  视图。这一组没有第二条写入路径。

## 2026-10-30 续：设置页的解释性脚注全部删掉

用户对着首屏截图指出这一屏的说明性脚注是冗余文字。删掉三处，三处都在解释「这东西是怎么运作的」，
而不是看这一行时要知道的事：

| 位置 | 删掉的句子 |
|---|---|
| Team 节脚 | "Where the team hub lives and who this phone is on it. The team tab reads the hub directly; your own host is reached exactly as before." |
| Server 节脚 | "Sign-in, the subscription and the saved pairing are on the account service. Both addresses are its bare https origin, with no path." |
| Subscription 节脚 | "Billed through your Apple ID. Cancel anytime." |

上面「摘要只印主机名」那一条因此换了依据：行上不印 scheme 不是因为有脚注写着，而是因为每一行都重复
同一个 https 本来就是噪声。地址的形状仍有人回答——保存时的校验把 `LocalizedError` 的句子放在字段下方，
比一句常驻的格式说明离出错的那一格更近。

留下三条，都不是解释而是状态或动作：存储段的 "You're looking at saved data. It refreshes as soon as the
host answers."（这一屏画的是缓存，不是实时）、通知段只在关闭时出现的 "Allow notifications for Whale in the
iOS Settings app."（唯一能改这条的地方）、Server 段在草稿改动时的 "Saving signs you out: a session belongs
to the server that issued it."（就在按钮上方，只在会发生时出现）。

## Alternatives considered

- **继续加留白、把 Save 顶出胶囊**：上一轮已证伪——留白已经按胶囊预留，组末尾才是问题；再加留白只是把列表的
  滚动末端继续往下推。
- **系统 `DisclosureGroup`**：[分组列表那一次](2026-10-27-settings-grouped-list-redesign.md)实测它的箭头是另一种
  字形与粗细、子行整体右缩，同一张列表会出现两种折叠与两条图标列。原样沿用那条结论。
- **把折叠状态记进 `@AppStorage`**：与存储段、订阅段的做法不一致，而且会让「点开才编辑」在下一次启动变成一个
  看不见的模式差异——同一屏两个折叠行为不同比都不记忆更难预期。
- **保留节头 `Server`，把行标题改成 `Addresses`**：与用户拍板的「标题 Server」不符，且会多出第三个词来解释一个
  组只有一行的情况。
- **校验失败也折回，把原因挪到节脚**：脚注在组外，折回后字段、错误与按钮一起消失，「改哪一格」的句子离出事
  的那一格更远。失败保持展开是这一条的直接结果。

## Consequences

- **`-WhaleSettingsFoot 1` 保留**：折叠态的首屏不再需要它，但展开态那一屏（两格 + Save + 两段脚注）比一屏长，
  仍然要靠它把组的末端停在可滚范围末端，截得到「Save 完整、胶囊在下方」的证据。它停靠的锚点（存储折叠行）
  与 Server 组的相对位置没有变。
- **新增 `-WhaleServerOpen 1`（DEBUG only）**：命令行不能点，展开态的证据要有一条可复跑的入口；形状与
  `-WhaleOpenLog` 相同，release 构建里两条路都不存在。
- 首屏从「九组折在 Server 组末尾」变成「Server 组只占一行」，Save 只在展开态出现；组变短后它下面各段整体上移。
- 证据：`make check` 全绿（1459 个测试、结构与对齐守卫）；`xcodebuild -sdk iphoneos -destination
  'generic/platform=iOS'` 成功；真机装一次，静止首屏（折叠态）与 `-WhaleServerOpen 1` 展开态各一张截图。
- 未证明：真机 UI 用例走不通——2026-10-30 本机 `xcodebuild test` 的 DTX 通道实测间歇性以 74 退出（运行器起来后
  拿不到 IDE 配置），所以「点开展开」只有单元测试与被 DEBUG 参数驱动的截图，没有真机点击用例。
