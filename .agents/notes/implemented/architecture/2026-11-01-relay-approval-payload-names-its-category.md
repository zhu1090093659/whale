# Agent Note: 走中继的审批横幅也带上了那个分类名

Status: implemented

## Problem

[审批横幅上的两颗按钮，靠载荷里的一个分类名才画得出来](2026-11-01-approval-banner-names-a-category.md) 把分类名补进了桥的**直连**载荷，并把中继留成下一张卡。中继的载荷不由桥拼：桥只发四样东西（`event` / `sessionId` / `title` / `workspace`，见 `host/relay.ts` 的 `buildRelayNotification`），载荷由本仓服务端自己拼（`Server/go/internal/api/apns.go` 的 `buildAlertPayload`），而它当时只产出 `aps` / `w` / `s` / `st` / `url`。于是同一台手机上看得出投递路径：直连来的审批横幅有两颗按钮，走中继来的同一条审批没有——投递路径是部署时的基础设施选择，用户不该从横幅上认出它。

缺口只在服务端这一侧。桥发给中继的请求体里已经有 `event`，而审批这个分类与 `event` 一一对应；客户端也早已静态注册了 `dev.dsh.Whale.category.approval` 并会读它（`Remote/Sources/RemoteKit/NotificationDecisions.swift:193`，App 每次启动把它交给 `setNotificationCategories`）。因此本次不用新契约、不用改桥、一行 Swift 都不改。

## Decision

**一、服务端按 `event` 自己补 `aps.category`，请求体一个字段都不加。** `buildAlertPayload` 在 `event == "approval"` 时把 `aps.category` 设成常量 `pushApprovalCategory`，其余事件留空——`alertAPS` 上这个成员带 `omitempty`，所以非审批事件里**这个键整个不出现**，不是空串也不是 `null`。顶层仍是 `aps` / `w` / `s` / `st` / `url` 五个键：分类是 `aps` 自己的成员，不是第六个键，位置在 `aps.sound` 之后，与协议 [§28.4](../../../../docs/protocol-v1.md#284-载荷与隐私) 的示例逐字一致。

**二、名字归客户端，服务端是一次复制。** `pushApprovalCategory` 与客户端的 `NotificationCategories.approvalIdentifier` 逐字相同。单测里把这个字符串再逐字写一遍，而不是引用服务端常量：两边任何一边被改都会红。

**三、兼容性靠「缺席即老行为」。** 新客户端收到不带分类的审批（旧服务端），横幅没有按钮，点开照旧走 `url`，行为与今天逐字节相同；老客户端收到带分类的审批，命不中已注册的分类就只是普通横幅，多出来的成员它不认识，也不必认识。协议 §28.4 早在 [上一张卡](2026-11-01-approval-banner-names-a-category.md) 里把这个键写成「仅 `st=approval` 时的可选成员」，所以这次不改 `proto`、不改 `minor`、不新增能力名，只把服务端补到与那份已冻结的协议一致。

**四、人侧契约按实际改正。** [account-and-subscription §10.6](../../../../docs/account-and-subscription.md#106-载荷) 原来写「与桥的直连载荷逐字一致」，对审批已经不成立；现在写的是「顶层五键一致，审批这一项多一个 `aps.category`，其余逐字一致」，并说明了这个键由服务端按 `event` 补、桥的请求体不需要多传字段。

## Alternatives considered

- **让桥在请求体里多传一个 `category` 字段。** 落选：那是一次跨仓的中继契约变更（`host/relay.ts` 的请求类型、服务端的请求体解析、两仓各一组测试），换来的却是一个服务端本来就算得出来的值——分类与 `event` 一一对应，多传一个字段只是多一个可以对不上的输入，并且让「谁拥有这个名字」变成两边都要维护。
- **桥把整段 `aps` 传过来，服务端原样透传。** 落选：载荷拼装归服务端所有，透传会把时间戳补全、隐私过滤、`apns-topic` / `push-type` 这些既有职责劈成两半；实况卡的 `asOf` 与 `stale-date` 已经是同一个理由的现成反例（见[推送两条投递路径的载荷一致性](2026-10-30-push-relay-payload-parity.md)）。
- **每个事件都带分类，客户端自己按 `st` 挑。** 落选：`aps.category` 是平台查找分类的唯一入口，带一个不存在的分类名等于把「没有按钮」换成「有一个空分类」，而 §28.4 已冻成「其余事件整个键缺席」。
- **客户端在通知落地那一刻按 `st` 改名。** 做不到：那要 `aps.mutable-content` 加一个 Notification Service Extension，为一个静态分类引入一个扩展进程与一份缓存，收益为零。上一张卡为**提问**保留了这条路，审批不走。

## Consequences

- **走中继的审批横幅现在有出现「批准 / 拒绝」两颗按钮的条件**：载荷里有 `aps.category`，客户端那侧的分类已经注册好，命中即画。**仍然没有真机验证**：它需要一台解锁的真机与一次真实 APNs 投递（本仓没有 `.p8`），真机是独占资源，本次未占用。
- **两条测试钉住这件事**，都走完整的 `POST /v1/push/relay` 到假 APNs 的路：
  - `TestPushRelayApprovalPayloadNamesTheClientCategory`：审批载荷恰好等于「原来那五个键逐字不动 + `aps` 里多一个 `category`」（整份载荷与期望 JSON 深比），取值逐字等于客户端注册的那条，`aps` 恰是三个成员，顶层仍是五个键，且 `category` 排在 `sound` 之后。
  - `TestPushRelayOtherEventsOmitTheCategoryKey`：`turn-end` / `turn-error` / `question` 三条载荷里 `category` 这个**键不存在**——以 map 的存在性判（`aps["category"]` 的 `present`），另加一条原始串断言 `strings.Contains(call.Raw, "category")`，连这个词都不许出现，比只按键判更严；外加 `aps` 恰好两个成员。
  - 两条都做过变异验证：把分类改成所有事件都带，第二条即红；把名字改错一个字符，第一条即红。
- **取代关系**：上一张卡的 `## Consequences` 里那两段已按本卡的实现改写为现在时，并链回本条（`a6c7cbf`），那条记录里不再有指向「下一张卡」的说法。实际口径以本条与 §10.6 为准。
