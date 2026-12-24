# Agent Note: 只拨这台手机配对的那台宿主，套餐行不再自相矛盾

Status: implemented

## Problem

三个缺陷，前两个同一句错话：**一个 pair 里的地址被当成了「部署的」，而它们其实是「某台 Mac 的」。**

**一、配对码里的中继地址被编译进包的缺省宿主顶掉。** 真机日志（iPhone 17，Documents/dsh-remote-*.txt）：

```
HOST pairing with wss://91bfa271f7be2172.dsh-market.com, no relay named; the handshake runs on a link of its own
LINK start wss://8957f5eb13560cdc.dsh-market.com/ios/v1 lan=wss://91bfa271f7be2172.dsh-market.com
```

码给的是宿主 B（`91bfa271f7be2172`），拨出去的是宿主 A（`8957f5eb13560cdc`，即 `AppModel.defaultOrigin`），A 回 `token-invalid`，配对在一张没有错的码上失败。原因是 `AppModel.pairHost` 交给 `OriginFailover.standard(stored:relay:)` 的第二参是 `relay ?? defaultOrigin`：码没带第二半时用部署缺省顶替，于是 A 成了主候选、码里的 B 被降级成 LAN 快速路径。

**二、冷启动拿上一台宿主记住的 relay 去拨。** 同一天的另一段：

```
APP Whale up, setting=wss://91bfa271f7be2172.dsh-market.com relay=wss://8957f5eb13560cdc.dsh-market.com, lan=...
LINK start wss://8957f5eb13560cdc.dsh-market.com/ios/v1 lan=wss://91bfa271f7be2172.dsh-market.com
LINK hello ok ... auth=unpaired
LINK state=live-unpaired
```

设置是 B，relay 却是 A。`AppModel.pair(stored:)` 的答案当时是 `OriginLedger.relay() ?? defaultOrigin`：B 这一行没记录过会合点（B 没公告自建中继），于是落到 `defaultOrigin`——那正是 A 的地址。A 不认识这台手机，回 `auth=unpaired`；socket 起来了，于是 `state=live-unpaired`，手机在这一轮启动里一直停在那条链路上，而 B 名册里的设备行（`dev_TRtiVEgHdZ2sVg3X`）完全有效。同一个 fallback 在切换宿主的路径上也在：`pair(for host:)` 用 `host.relayOrigin ?? defaultOrigin`。

**三、Settings 的套餐行与账号徽章互相矛盾。** 徽章读 `entitlement.tier.title`（`Pro`），下面是 Subscription 的主行；服务端直接授权的账号（`source` 非 `appstore`、`expiresAt` 为 null）没有 `expiresAt`，`SubscriptionSection.planTitle` 的四个分支里没有一格接得住它，最后一个分支把它报成 `No active subscription`——「没有续费日期」被说成了「没有套餐」。

## Decision

一处规则，两个入口，加一条独立的小规则。

**规则一：一个地址里那 16 位 host id 就是它属于哪台 Mac。** `RelayAnnouncement.hostID(in:)` 按既有的两个会合点后缀读它（与派生第二候选同一条读法），`RelayAnnouncement.namesSameHost(_:_:)` 说两件事：两边都读得到 id 且不同才是「两台 Mac」，读不到 id 的一方（LAN 地址、人手打的地址）**不构成反对证据**——把沉默读成不符会把每一个快速路径都拒掉。

**规则二：`OriginFailover.standard(stored:relay:)` 的第二参改成可选，并在这里判定归属。** 没有记录过会合点时只拨手里那一个地址（`OriginFailover(relay: stored)`），不再允许调用方用部署缺省填补；两个地址属于两台 Mac 时保留 `stored`、把另一个整个丢掉（不降级成快速路径——降级仍然是一次拨号，只是晚一点、照样拨到别人家）。`following(_:)` 用同一个判定拒绝别的宿主的公告，返回自己，于是「有没有变化」这个问题仍然问得准。

**规则三：其余两个入口同样按行取值。** `BridgeClient.adoptAnnouncement` 不采信也不记录不属于自己所拨宿主的公告（否则脏记录会成为下一次启动的首拨）；`AppModel.rendezvousForThisHost()` 让账本里那条记录既进不了 pair，也不配触发冷启动那一次自造纪元。地址解析侧：`AppModel.pair(stored:relay:)` 的 relay 来自 `recordedRelay(ledger)`（当前那一行的 `relayOrigin`，没有行才用部署缺省），`pair(for host:)` 与 `pairHost` 各自只用手上那台 Mac 的事实，`ConnectionDescriptor` 通过同一份 `HostLedger` 读同一个来源。

**规则四（套餐行）：判定顺序先看档位再看日期。** 新文件 `Remote/Sources/RemoteKit/Billing/PlanSummary.swift` 把这一行抽成纯函数，`SubscriptionSection.planTitle` 只剩一行调用。顺序：试用 → `Renews …` → **付费档且 `expiresAt == nil`** → `Couldn't load your plan` → `No active subscription`。

改动前后（`planTitle`，同一个输入逐格对照）：

| 输入 | 改前 | 改后 |
| --- | --- | --- |
| `pro`, source `grant`, 无 `expiresAt` | `No active subscription` | `Pro, no renewal date` |
| `plus`, source `grant`, 无 `expiresAt` | `No active subscription` | `Plus, no renewal date` |
| 有 `expiresAt` | `Renews <日期>` | `Renews <日期>`（同一句话，同一格式化调用） |
| 试用中 / 试用已结束 | `Free trial, N days left` / `Your free trial has ended` | 同 |
| 免费档、无日期 | `No active subscription` | 同 |
| 没答上来且有错误 | `Couldn't load your plan` | 同 |
| 没答上来、无错误 | `No active subscription` | 同 |

## Alternatives considered

- **把 `defaultOrigin` 去掉或改成 nil**：落选。一台没有任何宿主的新装手机只有它可拨，那是「部署的宿主」唯一成立的场合；删掉它等于让这类手机没有地址。
- **只改调用点、规则留在 App 里**：落选。四条路（启动、typed 地址、切换、配对握手）各写一遍「用哪一行的 relay」，正是这次两个缺陷的成因；规则写在 `OriginFailover` 里，一个纯函数就能证完，app 那边只剩「我手上是哪台 Mac」这一件事。
- **把不匹配的 relay 降级成 LAN 快速路径（而不是丢掉）**：落选。降级仍然是一次拨号，只是排在主候选失败之后；而报告里的症状正是「第一次拨号就拨错了」，把它挪到第二次只是让错误来得晚一点。
- **`hello` 回 `auth=unpaired` 时拆掉 socket 并换地址**：落选。①配对屏与「就地重新配对」都要靠一条 live-unpaired 的链，拆掉它等于让手机再也配不上对；②`unpaired` 分不出「拨到了别人家」和「自己的宿主忘了这台设备」，协议 §37.7 也明写凭据类拒绝不触发候选切换。所以这里以**预防**代替事后回落：错的那条地址不再进 pair，于是「停在别人家」这个状态不再有入口——除非自己的宿主真的忘了这台设备，那时停在 live-unpaired 是**故意**的。
- **给 `RelayRelaunchSwitch` 加第十种 `Reason`（公告属于别的宿主）**：落选。§37.8 的冻结文字写明「九种理由」，docs 的既有文字不改；同一个判定放在 `AppModel.rendezvousForThisHost()`，开关连「有没有公告」这一问都问不到。
- **在 `ConnectionDescriptor` 里照抄那两个 `UserDefaults` 键的 JSON 解码**：落选。`HostLedger` 是值类型、一次解码，抄一份就是第二个「这台手机在哪台宿主上」的答案。
- **把套餐行的判定留在 view 里，改成一个可测的 extension**：落选。`Remote/App` 不在 SPM 的测试目标里（`swift test` 只编 `RemoteKit`），view 里的分支测不到；抽到 `RemoteKit` 才有那 7 条断言。

## Consequences

- **配对**：码里给中继地址（`<id>.dsh-market.com` / `<id>.relay.chatwithai.icu`）时，主拨号就是它；码里给 LAN 地址时语义不变——码同时带两半（`url` + `origin`）仍旧是「中继先、房间地址在后」，只带 LAN 一半时直接拨那个房间地址（改前是先拨部署缺省那台 Mac，也就是缺陷一本身）。
- **冷启动/换宿主**：首选只可能是当前那一行自己的 `origin`/`relayOrigin`；`defaultOrigin` 只在「这台手机一台宿主都没有」时出现。切换与 typed 地址两条路都不再带上一台的地址。
- **套餐行**：服务端授权的付费档有了自己的句子；其余四种文案一字未动。
- **没有削弱的既有语义**：公告只在下一轮连接纪元生效（`rearmWalkIfNeeded` 与 `adoptAnnouncement` 的时序一句未改）；免费档不采信公告（`RelayAnnouncement.permits` 未动）；LAN 快速路径顺位（`standard(stored: LAN, relay: R)` 仍是 relay 先、LAN 后，`RelayTierTests.noAnnouncementIsTheOldPair` 一字未改地通过）；凭据类拒绝不换地址（`FailoverWalk.step` 未动）。
- **现有测试只改了一处输入**：`OriginFailoverTests.launchArgumentOutranksTheOrder` 从 `stored: nil` 改成 `stored: relay`，因为 `stored` 现在非可选——这台 app 永远持有地址，而该用例走的是 `launched` 分支，`stored` 不参与判定，两个期望值一字未改。
- **新增测试**：`One host per pair` 四条（码里的中继地址是首拨；两台 Mac 不进一个 pair；换宿主后上一台的地址一条也进不来，含被记录的公告；无 id 的地址不构成反对证据）与 `Plan row` 三条（授权付费档的新句子；四条旧句子原样；试用优先且付费档的试用仍倒数）。`cd Remote && xcrun swift test`：1772 tests / 227 suites 全绿。
- **app 侧没有单元测试**：`Remote/App` 由 `Whale.xcodeproj` 编，不进 SPM 测试目标。这一半的证据是 iOS 构建（Duo 模拟器目标）`** BUILD SUCCEEDED **`，以及把 App 的四条解析路径压进 `OriginFailover.standard` 之后剩下的那句「relay 从哪一行取」。
- **未验证的一格**：真机端到端（`-WhaleOrigin` 那条 DEBUG 通道之外的真实配对与冷启动）。这台机器上只能证明规则与编译，物理设备那一步由人手执行。
