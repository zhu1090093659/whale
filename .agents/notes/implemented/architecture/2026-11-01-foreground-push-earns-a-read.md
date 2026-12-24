# Agent Note: 前台一条推送买一次补读，后台同步两条路都不走

Status: implemented

## Problem

App 挂起期间发生的事，这台手机一个字都不知道。这件事本身不是新闻——实时性一直压在一条
WebSocket 上，而那条连接的寿命由 iOS 决定。新闻是：**它其实早就有一条已经付过钱的线索没用起来**，
就是推送。

四个既有事实，都是这一轮开始前就成立、且写在别处的：

1. **静默推送在契约层被否决。** [protocol-v1](../../../../docs/protocol-v1.md) §32.3 明写"不发静默推送：
   不出现 `aps.content-available`，不用 `apns-push-type: background`，不指望 App 在后台被唤醒去连一次"。
   桥侧（另一个仓库，不在本仓）的实现与之逐字一致。
2. **App 故意不声明后台模式。** [Remote/App/Info.plist](../../../../ios/App/Info.plist) 末尾那句
   "Deliberately absent: UIBackgroundModes, and any keep-alive" 是决定，不是遗漏；
   `BGTaskScheduler` 与 `beginBackgroundTask` 在 `Remote/` 内零命中。
3. **前台到达的推送原来只写一行日志。** 系统把一条到达交给 `willPresent`，那条路只做一件事：
   问 [NotificationPolicy](../../../../ios/Sources/RemoteKit/NotificationPolicy.swift) 出不出横幅，
   记一行，然后结束。[按会话静音那条记录](../feature/2026-10-31-client-notification-control.md) 把它写成
   "前台行为变了：会出横幅"——只到横幅为止。
4. **而协议早就要求到达即读。** §28.6 第 2、3 条："进屏之后按既有方法读事实"、"两种情况下都不要求去重、
   也不要求忽略——重复读一次事实的代价是零"。这一条此前只在"点开一条通知"那条路上兑现
   （`AppModel.landOnSession` 结尾的 `refreshPendingQuestions(reason: "link landing")`）；
   "不点、只是到达"这一半没有实现。

为什么这一半值得做，理由只有一条，但它足够硬：**socket 跟进程一起冻住**。
[SessionStore.foregrounded()](../../../../ios/Sources/RemoteKit/SessionStore.swift) 只在离开超过
`suspensionThreshold`（10 秒）时才换一条 socket；离开不到 10 秒就保留旧的那条，因为 iOS 也不会那么快
回收它。可冻结期间宿主广播出去的帧既没有重放的义务（§5：服务器不重放），也不会自己回来——屏幕上的名册
和提问停在冻结前那一刻。**一条推送是"这期间确实发生过事情"的唯一证据**，读一次事实是它唯一能兑现的动作。

## Decision

**判据是一个纯值，执行在 App，接线在两行。** 三样既有读，两个条件，没有第四条路：

- `RemoteKit/PushRefresh.swift` 回答"这次到达买哪几样读"：
  - **名册**（`session.list`，§9）永远读——一个回合结束最常改变的就是这一行的在跑与否；
  - **待答提问**（`question.list`，§24）永远读——§24.6 的"落地即读"换个入口；
  - **这一页**（`session.snapshot`，§8）只在到达点名的会话正是开着的那一页时读。别的会话的到达对这一页
    的行什么也没说，而这一次读在没有 `session.snapshot.since.v1` 的宿主上是一整个窗口；
  - 没有活链路时返回 `nil`，一个都不读：`refreshSessions` 与 `refreshPendingQuestions` 自己就会当场
    返回，写一句"读了"就是一句没有帧支撑的话。下一次 socket 起来时那两张表照旧会读，所以跨过这个洞
    不欠任何账。
- `AppModel.readFactsAfterPush(_:)` 只负责做，顺序就是便宜的两样先走、这一页最后。这一页走既有的
  `refreshTranscript()` → `realign(reason:)`，不新增修复路径。
- `PushRegistrar.deliveryDecided` 是唯一入口，**两条分支都读**：`NotificationPolicy` 回答的是"这条到达
  能不能出声"，不是"屏幕上这一页新不新鲜"；被静音或被免打扰挡掉的到达，与响的那一条一样是真事件。
- **不去重。** §28.6 第 3 条明说不要求去重，两次到达读两次——挨得很近的两条到达说的是两件刚刚发生的
  事，第一件的那次读里没有第二件。这条拒绝在 `PushRefreshTests` 里是一条断言，不是一个注释。
- 接线点在 `WhaleApp` 的 `push.attach(...)` 一处：那是组合根，`PushRegistrar` 拿不到 `AppModel` 的第二条路。

这一条**不取代任何既有记录**：§28 那条（[推送只送"有事发生"，不送状态与正文](2026-10-21-push-channel-notification-not-state.md)）
与按会话静音那条都还在原位，本记录补的是它们都没有覆盖的那半步——到达而不点。

## Alternatives considered

**BGTaskScheduler 定时补读（`BGAppRefreshTask`）。** 代价与限制四条，都得写在明处：它要的是
`Info.plist` 里的 `BGTaskSchedulerPermittedIdentifiers`（**不是** `UIBackgroundModes`——这一点必须说对，
否则读者会以为它撞的是第 2 条事实，而它撞的其实是"不依赖后台执行"这个立场），并且要在唯一的 delegate
（今天的 `PushRegistrar`）里注册一个 identifier；时点由系统决定、不承诺，一个不常打开的 App 可以几天
一次都不给；一次唤醒只有几十秒预算，够一次 `hello` 加两条读，不够"慢慢等一个慢宿主"；最要紧的是
**不可命令行证明**——模拟器上触发它要调试器里的 `_simulateLaunchForTaskWithIdentifier:`，本仓"三条门禁加
原始输出"的证据文化给不出证据。它换来的只有一件前台补读给不了的事：App 不打开时小组件也新鲜。
落选：为一个不承诺的时点付一份后台执行模式，并且买不到证据。

**扩契约加静默推送（`aps.content-available` / `apns-push-type: background`）。** 代价：§32.3 明文否决，
改它等于改一份已经冻结的契约；还要 `UIBackgroundModes: remote-notification`，与 Info.plist 那条决定正面
冲突；就算都推翻了，平台仍然只给约 30 秒、且不保证投递（低电量、被用户强制退出、预算耗尽都不投递），
载荷照 §28.4 也不能带正文——所以这条路的收益上限，恰好就是前台那条路已经拿到的那一件事。
落选：推翻两份既有决定，换一个不保证、上限相同的承诺。

**给补读加一个去重窗口**（例如 5 秒内第二次到达不读）。落选理由见 Decision：§28.6 第 3 条明说代价是零，
而窗口短到看不见也仍然是个窗口，被它吞掉的正好是唯一没人会去读的那一件。`PushRefreshTests` 里那一条
"连着两次到达两次都读"就是钉它的。

**把读放在回答系统之前**（`willPresent` 先读完再决定出不出横幅）。落选：系统问的是横幅，一个宿主往返挡在
一条通知与它的呈现之间，最坏情况是把该出现的横幅拖到超时。读跟在回答之后。

**被静音或被免打扰的那一条不读。** 落选：静音管的是"别出声"，不是"别更新屏幕"。同一条到达的两种命运
不该有两种事实。

**这一页无条件读。** 落选：见 Decision 的第三条——别的会话的到达对这一页什么也没说，而代价是一整个窗口。

**让小组件自己补一条更新源。** 这个 target 里没有 socket、也不许有
（[App Group 是唯一通道](2026-10-21-app-group-is-the-only-channel.md)）；它的时间线本来就每 15 分钟自己醒
（[WidgetSnapshot.swift](../../../../ios/Widgets/WidgetSnapshot.swift) 末尾那条 `.after(15 分钟)`），
它缺的不是"更勤"而是"App 那边有新事实时把它叫醒"——那件事已经写好了（`AppModel` 写完文件就
`WidgetCenter.reloadTimelines` 两张卡、`ControlCenter.reloadControls` 那一格），缺的只是"什么时候有新
事实"。本记录补的正是那一环，所以 widget target 一个字节没改：更新源补上了，但不是第二份数据。

## Consequences

- **前台一条到达换一到三帧既有读。** 名册在支持 §15 增量的宿主上是一次 delta；提问是一次小帧；
  这一页在公告 `session.snapshot.since.v1` 的宿主上是一次增量、在不公告的宿主上是整窗。
- **后台同步不做，后果写在这里，不许留白**：App 不在运行、或被系统挂起时，这台手机**一次读都不发生**。
  小组件的文件停在最后一次写入的 `writtenAt`，每张卡上那行 "As of …" 是它唯一诚实的说法；锁屏在 App
  关着时不会因为这次改动变新鲜。事件驱动这一路只覆盖"人已经在看着这个 App"的那段时间。要让锁屏在 App
  关着时也新鲜，只剩上面两条被否掉的路（BGTaskScheduler、静默推送），它们各自的理由见上。
- **不依赖通知权限，也不依赖登记。** 读发生在"系统把一条到达交给了 `willPresent`"这一刻，与这台手机有
  没有 `push.register` 无关——证据里两次运行都没有登记（权限未决），读照发。这也解释了为什么它能在
  一个没有 APNs 密钥的仓库里被证明。
- **一次到达可能让这一页多一次整窗基线。** 宿主公告增量能力时是增量；不公告时是整窗，失败会按既有规则
  在页面上留下 `transcriptGap` 的标记（`loadSnapshot` 的 `defer` 那一段）。这是"这一页只在被点名时读"
  这条门控存在的理由之一。
- **L0 仍是洞。** §28.8 的结论一个字没动：手机不在链路上时桥仍然不认领审批与提问，本次也不碰认领语义。
- **证据的边界。** 模拟器上 `simctl push` 在通知权限未决时仍会调用 `willPresent`（同时报
  `Repository could not save notification. Source is not authorized`，那是通知中心历史库拒绝落盘）；
  真机上未授权就是收不到。所以
  这一轮的原始记录（`docs/evidence/2026-11-01-card5-push-arrival-reads/foreground-read.log.md`）
  证明的是"到达之后客户端确实读了"，不是"未授权也能收到推送"，也不是真机锁屏下的投递（真机本轮仍锁屏，
  `devicectl` 原始报错在同一条记录里）。
