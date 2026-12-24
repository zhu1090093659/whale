# Agent Note: 锁屏卡照系统卡片的读法重排，玻璃的边界写清楚

Status: implemented

## Problem

空白卡修好之后，锁屏卡能画出来了，但读起来不像系统卡：38pt 的实心 App 图标是卡上最响的东西；头部印「1 running」、下面那行又说「Running」，同一个事实说两遍；字号只有 13 与 11 两档，名字与计时分不出主次；卡片自己再加 12/4 的内距，而系统 platter 本来就内缩——两层内缩把内容推得发虚。宝宝的判断是「丑，也没用上液态玻璃」。

**玻璃是能力边界，不是遗漏，而且是实测过的。** 查官方 SDK（iPhoneOS27.0 的 WidgetKit swiftinterface）：`WidgetTexture.glass` 与 `widgetTexture(_:)` 的可用性是 **visionOS 26, iOS unavailable**；iOS 侧实况卡唯一的表面旋钮是 `activityBackgroundTint(_:)`（默认 nil = 系统材质），它只能给 platter **上色**。

**在卡里调 `glassEffect` 的实测结果：卡直接空白。** 先看离屏：同一条卡、同一组夹具，`ImageRenderer` 渲染玻璃版本时整张卡都没画出来（只剩背景），`NSHostingView` 加 `cacheDisplay` 只画内容、没有材质——材质由 WindowServer 合成，进程内拿不到。再上真机：加了 `glassEffect` 的构建锁屏变空白，与离屏结论一致，已回滚。所以这张卡的玻璃只能是系统 platter 的那一层；我们自己画背景就是第二层玻璃，也正是空白的来源。

## Decision

**一、图标降级到 28pt（圆角 7）。** App 图标仍是这张脸上唯一的身份（沿用 [island-card-faces](../../../../.agents/notes/implemented/feature/2026-10-22-island-card-faces-and-display-name.md) 与 [one-live-card](../../../../.agents/notes/implemented/feature/2026-10-22-one-live-card-with-rows.md) 的 owner rule），但 Live Activity 不是通知：38pt 是通知图标的尺寸，28 才是 Apple 自己那些卡片的起手尺寸，名字因此重新成为第一眼。

**二、三档字号各司其职。** 15：会话名与右上计时（两个先被读到的东西，计时等宽）；13：状态行与问题块（这个会话在做什么）；11：只在两个以上会话时出现的计数限定词。预算仍是 {11, 13, 15}，这一面第一次把三档都用上。

**三、单会话不再印计数。** 「1 running」与行的「Running」是同一句话的两个位置；计数从两个会话起才带信息，阈值与灵动岛紧凑槽同源（`SessionActivity.runningListThreshold`）。旧卡（stale）仍是 `As of …`，规则没动。

**四、内距交还系统。** `horizontalPadding` 4→0：系统 platter 已经内缩，再补一次就是灵动岛那一侧量过的老坑；`verticalPadding` 12→10 只留一口气。（2026-10-23 的真机截图推翻了这一条：platter 并不内缩内容，内距必须由这张脸自己出，数字与证据见 [lock-card-brand-band-skeleton](2026-10-23-lock-card-brand-band-skeleton.md) 第九条。）

**五、图标随行数对齐。** 单会话（两行文字）居中骑在行上，多会话（列表比图标高）改为与首行对齐——居中会让图标漂到列表腰上，离开它引出的那个名字。

## Alternatives considered

**在卡里加一层 `glassEffect`。** 落选：系统 platter 已经是玻璃材质，再叠一层是双层玻璃加二次模糊；而且 `widgetTexture(.glass)` 在 iOS 上不可用这件事本身说明平台把材质选择留给系统。

**用 `activityBackgroundTint` 上色。** 落选：tint 只会让它更远离玻璃；这一轮要的是让系统材质显形，不是盖住它。

**保留 38pt 图标与通知的读法。** 落选：那是一张通知的排法，这张卡不是通知。

**保留「1 running」头部。** 落选：与行状态重复；同一件事不在两处说。

**把多行卡的行名降到 13、头条留 15。** 落选：行的名字就是这张卡的内容，多会话时每一行都该是第一眼可读；这一面用「行名 15 + 计数行 11」区分层级，而不是把行名压小。

## Consequences

- 三张离屏证据（仓外 `ImageRenderer`，374pt 宽、3x）：单会话（`docs/evidence/2026-10-22/live-card-single-session.png`）、多会话（`docs/evidence/2026-10-22/live-card-multi-session.png`）、旧卡（`docs/evidence/2026-10-22/live-card-stale.png`）。单会话卡内容高约 57pt，多会话（两行）约 118pt。
- 三处设计断言随之改写（测试就是设计规则的载体）：字号预算断言改成「三档各一职」；`theHeaderCountsTheSessions` 与 `theStatusIsNeverBlank` 改成「单会话头部为空、两个起计数」。`swift test` 899 例全绿。
- `SessionActivityLockMetrics` 的映射表与两处注释重写；`rowStatus` 11→13、新增语义写在 `rowName` / `clock` / `count` 的注释里。
- **玻璃一项以实测收尾（不是以推测收尾）**：真机加 `glassEffect` 会空白，已回滚；注释与本节记录了这个结论，免得下一轮再试一次同样的旋钮。
- **未证明**：真机锁屏上的最终观感要人眼（本机拍不了锁屏）；深色锁屏下次要与 primary 的对比度仍是上一轮留下的未证明项；28pt 图标在 3x 屏上（84 像素）是否仍清楚，需要一张真机锁屏图。
- 玻璃一项按能力边界收尾：iOS 26 没有给 App 加玻璃的 API，系统 platter 的材质就是全部；这条写在这里，免得下一轮有人再找一遍那个不存在的旋钮。
