# Agent Note: 锁屏只留一张实况卡，结束的卡不再留一分钟

Status: implemented

## Problem

宝宝在真机上抓到两张卡同时躺在锁屏上：一张写着 `Turn finished`（11:53），一张写着 `Running`（`5 running`）。判词是「锁屏界面只能保持一个卡，不然会非常臃肿，通知中心可以多个通知卡」。

驱动侧其实一直只开一张卡（`SessionActivity.cardCapacity` 为 1，见 [one-live-card-with-rows](2026-10-22-one-live-card-with-rows.md)）。两张并存不是「开了两张」，而是**结束的那张被系统留着**：回合结束时驱动用 `.after(now + 60)` 收卡，卡在锁屏上继续显示一分钟；而驱动这边已经把它从 `slots` 里移除，容量随即空出，下一个回合的卡立刻开场——两张就在同一块玻璃上碰面了。旧注释把这一分钟写成「够读完结果，又不至于变成家具」，单独看成立，叠在下一张卡上就不成立。

## Decision

**一、结束即收，不留窗口。** 回合结束或会话离册时一律 `dismissalPolicy: .immediate`（[ActivityDriver.swift](../../../../ios/App/ActivityDriver.swift)），`finishedWindow` 常量随之删除。锁屏上任何时刻最多一张卡，且那张卡永远是关于**正在跑**的那个回合。

**二、另一条路是互斥的，不是更好。** 要保住「读完结果」的一分钟，唯一的做法是让结束的卡占着容量、这六十秒不给新卡开场——那会把最该显示「正在跑」的一分钟让给一张写着 `Turn finished` 的旧卡。两条路只能选一条，选的是让锁屏诚实反映当下。

**三、结果去哪了。** 回合结束这件事由桥侧的 push 通知承载（[push-channel-notification-not-state](../../../../.agents/notes/implemented/architecture/2026-10-21-push-channel-notification-not-state.md)），通知中心本来就可以叠多条；实况卡不再是「结果展示面」，它只回答「现在有什么在跑、什么在等人」。


**四、卡不是只有 App 会结束。** 装上新包之后锁屏上仍然是两张，设备日志给出了原因（`Documents/dsh-remote-2026-10-23-1792728415.txt`）：桥按 §29.7 用 APNs 的 `end` 结束卡片，而「正常结束」那个 payload 故意不带 `dismissal-date`，于是 iOS 按自己的默认把**已结束的卡继续留在锁屏上**；App 这边读到 `activityState` 不是 `.active`，就当作「系统已经收走」释放槽位，5 毫秒后给下一个回合开新卡。日志原话：`dropped the card for cc16cf40: the system took it down; 0 left`（12:11:42.387）紧接 `started a card for 943fd702`（12:11:42.392）。所以「结束即收」只管得住 App 自己结束的卡。外部结束的卡还要有人把玻璃撤掉，而 App 是唯一能做这件事的一方：发现卡片处于 `.ended` 时立刻再用 `.immediate` end 一次，并且在它真正 `.dismissed` 之前不给新卡开场（最多等 3 秒，超时就放手——「一张卡都没有」比短暂重叠更糟）。
## Alternatives considered

**保留一分钟窗口（`.after(now + 60)`）。** 落选：系统拥有那张卡，驱动无从撤回；窗口期内新卡一开场就是两张，正是这张真机截图。

**窗口期内不给新卡让位（把结束的卡算进容量）。** 落选：六十秒里锁屏显示的是旧卡，而这一分钟通常正是有新回合开跑的时候——用「看起来坏了」换「不臃肿」。

**把窗口缩到几秒。** 落选：几秒的重叠仍然是两张，只是更难被抓到；而且这几秒同样是新卡最可能开场的时刻。要「任何时刻只有一张」就只能是立即收。

## Consequences

- 回合结束时卡面直接消失，不再有 `Turn finished` 的停留画面：这是这条规则的代价，写在这里而不是让下一个人去翻 git。四词表里的 `Turn finished` 仍然存在（`SessionActivityState.phraseTable`），它服务的是旧卡与灵动岛的说法，不是这一分钟的停留。
- `ActivityDriver.swift` 少一个常量、少一条分支；`keepOrEnd` 的两种结束（回合结束、会话离册）现在共用同一个策略。
- **未证明**：真机锁屏上的实际收敛（需要两个回合连续发生的场景下拍锁屏）；通知中心是否如预期只剩 push 通知、没有实况卡残留；被系统在别处保留的旧卡（例如关机重开、或 iOS 自己的保留策略）是否会再出现。
- 与 [one-live-card-with-rows](2026-10-22-one-live-card-with-rows.md) 的容量结论一致，不取代它：那一轮说的是「一张卡里排多行」，这一轮说的是「锁屏上只有一张卡」。
