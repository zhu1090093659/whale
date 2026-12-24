# Agent Note: 通知上的一颗按钮就是一个决定，实况卡上的那一颗只替一个会话说话

Status: implemented

## Problem

三条系统入口都停在同一个地方：看见有事，然后自己把 App 打开。§28 的通知只带一个 `url`（点开就导航，§28.6 rule 1），
§29 的实况卡明写"卡是玻璃，不是入口"（§29.8），语音与快捷指令那边只覆盖"单题、单选、纯选项"（`ShortcutQuestion.answers`
的三条拒绝）。于是最需要人做决定的那两个事件——一道待答提问、一次待批审批——恰好多绕一步：解锁、找 App、进会话、找卡片。

审批这一步的成本是有截止的：§3 里两分钟的沉默等于 `unavailable`，人不打开 App 就等于默认拒绝。所以"横幅上就能批"
不是省一次点击的装饰，它决定一次审批是不是还来得及。

## Decision

**一、按钮的名字就是决定本身，动作落到既有的 resolve/answer 路径。**

`RemoteKit/NotificationDecisions.swift` 定义 `NotificationDecision`（`.answer(key, questionID, option)` 与
`.approval(decision)`），它的标识符是一段 base64url 的 JSON，随 `UNNotificationAction` 的 identifier 往返。选择 base64url
而不是分隔符拼接，是因为选项标签是任意文本（中文、斜杠、管道、换行都在用例里），任何"自己发明的分隔符"都会在这一层
出 bug。审批不带会话 id：§28.4 的载荷里有 `s`，两个决定永远是那两个词，所以审批分类是**一条静态注册**，被这台手机收到的
每一条审批共用。

**二、哪些卡片长按钮，规则与 Siri 共用一条。**

单题、单选、有选项、选项不超过 4 个（横幅最多画这么多，折叠起来的那一个等于不存在）→ 一个选项一颗按钮，标题是选项标签
（超过 24 字截断，标识符里保留完整标签，因为答回去的是标签本身）。多题、多选、填空、超限 → 一颗按钮都不长，理由句子来自
`ShortcutQuestion.unpickable` 与 `ShortcutQuestion.multiSelectNeedsTheApp`，与语音那边逐字同一句。多选在这里是**拒绝**而不是
"只给一个"：横幅一次只能点一颗按钮，点一颗就等于替人少选，半份答案比说清楚更糟。

**三、注册发生在启动与每次待答卡片变化时，因为分类真正要紧的那一刻进程正在睡觉。**

`PushRegistrar.refreshCategories()` 把 `store.questions` 交给 `NotificationCategories.categories(for:)` 折成系统类型，并在
`withObservationTracking` 观察 `questions` 时重注册（与既有的链路观察同一个形状）。一条横幅到达时 App 多半被挂起，
它不可能在那时注册任何东西——所以注册必须提前，而且必须跟着卡片变化走。

**四、点下去之后走的仍是那一条路，只是没人看着。**

动作交给 `IntentRuntime`（与 Siri 快捷键同一个入口：自拨一条 socket、有界等待、跑 shipped 的 store 路径、跑完就断），
因为一次按钮点击可能把 App 在**没有屏幕**的状态下拉起来，那时界面层的 store 还没接上。系统的 completion handler 会被
一直握到帧真的发出去为止（`NotificationResponseHandler` 那个 `@unchecked Sendable` 盒子就是这个用途）：先答"做完了"再拨号，
是让系统在决定送到之前把进程挂起。失败不会沉默——它变成一条标题为「没有送达」的本地通知，正文就是 `ShortcutFailure` 或宿主
自己的那句话；成功不再出第二条横幅（卡片消失与页面上的字就是回执）。**没有任何默认答案**：每一条帧都来自人自己的一次点击。

**五、语音与快捷指令补齐审批与多选。**

`ShortcutQuestion.answers(request:picked: [String])` 是多选形态（重复标签算一次，空选、未提供的标签、单选却选两个都是拒绝，
且不 trim 成"第一个"）；`ShortcutApproval` 是 `approval.resolve` 那两个值的类型化形态；`ResolveApprovalIntent` 让它能被
Siri 与快捷指令调用，参数是一个两值枚举而不是自由字符串。审批落在 store 自己会画的那张卡上（`SessionStore.approval`，该会话
最新一条仍在等的请求）——§28.4 的载荷只给会话 id，另立一条"哪张审批"的规则就等于替人认一张他没看见的卡。

**六、实况卡上也有了一颗按钮，而且只在它说得清主体的时候才出现。**

`RemoteKit/LiveInterrupt.swift` 定义 `LiveInterruptRequest`（schema 1、`sessionID`、`requestedAt` 毫秒、一条一个文件、
目录 `live-interrupts/`、90 秒后过期）与写入/读取/排空它的 `LiveInterruptStore`。按钮是 Widgets target 自己的
`InterruptSessionIntent`（`LiveActivityIntent`）：它只往 App group 里新增一个请求文件，别的一个字都不做——扩展里没有拨号，
也永远不会长出来。App 侧被复用为**唯一**打断路径的是既有的 `IntentRuntime.interrupt(sessionID:)`：`AppModel` 在启动与每次
回前台（`didBecomeActive`）排空那个目录、丢弃过期项，然后把剩下的交给它。主体规则写在 `SessionActivityInterrupt.target`：卡片
自己在跑、只有一趟在跑、最多一行，缺一条就不画按钮。理由与被否掉的备选见下面两节。

## 实况卡上的打断入口：已交付

上一轮记的是“不做”。这一轮把它做出来了，形状就是当初写在「不做的部分」里的那一份，只是多了一条主体规则。

**契约（`RemoteKit/LiveInterrupt.swift`，由 `swift test` 钉住）**：`LiveInterruptRequest` 是 schema 1、`sessionID`、
`requestedAt` 毫秒、目录 `live-interrupts/`、一条一个文件、`maximumAge` 90 秒。写入是“新建文件 + 原子 rename”，没有读-改-写，
所以两个进程各自追加都不会丢更新。`LiveInterruptStore.drain` 先列目录、**先删掉全部文件再动第一个请求**，因此投递是
at-most-once：两个进程或两次场景事件重叠，也不会把同一个回合打断两次。过期项与读不出的文件被删掉而不是重试，否则这条队列会被
一个坏文件永久堵住。

**按钮（`Remote/Widgets/InterruptSessionIntent.swift` 与 `SessionActivityWidget.swift`）**：`LiveActivityIntent` 定义在 Widgets
target 自己身上，`perform()` 只做一件事——`LiveInterruptStore().write(sessionID:)`。`supportedModes` 是
`.foreground(.immediate)`，因为请求只有在 App 排空时才变成帧；`isDiscoverable = false`，它不是给 Siri 的短语。**扩展里没有一行
凭据或传输的调用**：这一轮新写的两个文件里，只有 RemoteKit 的值类型与 App group，`perform()` 是唯一那个
`LiveInterruptStore().write(sessionID:)`。**链接层面分不开，运行期才分得开**——`Remote/project.yml` 让 WhaleWidgets 依赖
RemoteKit 这个包，包库整块静态链进扩展二进制，`BridgeClient`（`URLSessionWebSocketTask`）与 `SecretStore`（Keychain）都在里面；
成立的是更弱、也可复核的那条：这个进程从不构造、也从不使用它们（口径与依据写在 `Remote/Widgets/WhaleWidgets.swift`）。

**App 侧（`Remote/App/Intents/LiveInterruptDrain.swift` 与 `AppModel`）**：`start()` 排空一次（锁屏上的一次点按就是一次启动），
`UIApplication.didBecomeActiveNotification` 每次回前台再排空一次，一个 `interruptDrainInFlight` 旗标挡住两次排空重叠。每条请求
最终落在 **`IntentRuntime.interrupt(sessionID:)`**——与通知上的那颗按钮、与 Siri 快捷键同一个入口，自拨自断，没有第二条打断路径。
失败只写日志、不重试：请求在动它之前就已经被删掉了，重试等于让人按一次、停两次。

**主体：一颗按钮，且只在卡片说得清主体的时候。** §30 的 `rows` 只有 name / status / phase，**没有会话 id**，所以“每个 running
的会话一行一颗”在这条线上根本做不到——那颗按钮只能猜哪一行是哪个会话，而停错回合是这层表面唯一不能犯的错。于是规则收窄成
`SessionActivityInterrupt.target` 的四条：卡片不是 stale、卡片自己的 phase 是 `running`、`runningCount <= 1`、`rows.count <= 1`。
四条全中时，“这一趟”就是这张卡自己的 `attributes.sessionID`，按钮指向它，可及标签是动词加会话名（`Interrupt <name>`）。
从两个会话起，卡片回到玻璃——那正是 §29.8 原本的样子，因为那时它证不出主体。

**当初那三条理由各是什么下场**（保留，因为它们仍然成立，或者已经被代价换掉）：

1. **延迟**（扩展不能拨号，按钮只能把手势延后成一次启动）：仍然成立，这次接受。接受的理由不是延迟变小了，而是**主体变唯一**
   了：当且仅当这趟就是卡上那唯一一趟时按钮才存在，所以“人无法确认自己停的是不是那一次”这个风险被画进了按钮的出现条件。
   消不掉的代价写在 Consequences：一次点按会额外开一条 socket，而按钮的响应延迟取决于 App 能否冷启动。
2. **主体说不清**：已解决，办法就是上面那条收窄。代价是实况卡在两个以上会话时仍然没有按钮——这是这条设计有意留下的洞，
   不是漏做。
3. **没有证据通道**：仍然成立，而且这一轮**没有**变好：锁屏上按钮的渲染、以及平台把点按真的送进 intent 的那一步，这台设备上
   都拍不到也点不到（`devicectl` 出黑帧；锁屏态下 `process launch` 报 `Locked`）。所以这一轮的证据是单测、编译与日志，不是
   截图；`SessionActivityWidget` 的 DEBUG 探针多记了一个 `interrupt=` 字段，是将来有解锁设备时唯一能自查的东西。

**替代方案仍然在，没有被撤**：通知那条通道依旧是可以被截屏、被点、被日志记下来的那条路，审批仍然走它。实况卡上的这颗是补充
而不是替代：通知说的是“有事发生”，卡片说的是“这一趟还在跑”。

## 缺口：宿主还欠一个键，契约草案如下

**已核实**（`~/code/dsh-web/packages/dsh-remote-bridge/src/core/push.ts` 的 `buildPushNotification`）：桥发出去的载荷只有
`aps.alert` 与 `aps.sound`，**没有 `category`**。而 iOS 只在 `aps.category`（或内容里的 `categoryIdentifier`）命中一条已注册分类时
才画按钮——载荷里没有它，横幅就永远是"只能点开"的那一种，客户端这边做得再全也点不着。这是这次改动唯一的、也是硬的一条外部依赖。

草案（属于 `dsh-web` 这一侧，本仓不改，§28.4 的"六键"因此要变成七键，需要一次规格追加）：

| 键 | 值 | 何时 |
|---|---|---|
| `aps.category` | `dev.dsh.Whale.category.approval` | `st=approval` |
| `aps.mutable-content` | `1` | 将来要按提问给选项按钮时 |

审批这一格足以让"批准 / 拒绝"今天就能点：分类是静态的，载荷里的 `s` 就是主体。提问这一格做不到——每个提问的按钮是它自己的
选项，只有客户端知道，而载荷不许带正文（§28.4 的隐私条）；所以选项按钮要么由一条 Notification Service Extension 用
`mutable-content` 在落屏前把 `categoryIdentifier` 改成这台手机按卡片缓存注册的那一条（缓存里存的就是 `question.request` 原始帧，
见 `CachedPendingQuestion`），要么只能等宿主把选项写进载荷——后者与 §28.4 的隐私结论冲突，不建议。

**兼容性**：分类缺席时这条路径逐字节等于今天——没有按钮，点开照旧导航。客户端不因为"载荷没有分类"关掉任何既有行为。

## Alternatives considered

- **实况卡每个 running 的会话各一颗按钮。** 落选：§30.2 的 `rows` 只有 name / status / phase，**没有会话 id**，按钮只能猜主体；
  停错回合不可挽回，而猜错的概率随会话数增长。改用“只有一趟在跑时才出现一颗”。
- **用 `whale://session/<id>?interrupt=1` 深链代替请求文件。** 落选：深链是导航路由，任何 App 都能构造，而这条路由带的是破坏性
  动作；`DeepLink` 对未知路由的行为是“打开然后什么都不做”，让它承担打断等于给这条动作开一个外部可触发的入口。请求文件只在 App
  group 里，写入方只能是这台手机自己的扩展。
- **让扩展自己拨号、或者把 `BridgeClient` 搬进共享模块。** 落选：这正是 `WhaleWidgets` 存在的理由（§2），一行都不许进；这一轮
  的按钮用的是“扩展写文件、App 拨号”，代价是一条 90 秒的窗口，换来整个 target 的边界不破。
- **排空时边读边删。** 落选：两次排空重叠时会各读到一次，同一次点按会打断两趟。改成“先删完再动”。
- **把排空挂在 `scenePhase` 的 `.onChange` 上。** 落选（本轮）：那一段在 `WhaleApp`，不在这次的可改范围；`didBecomeActive` 是
  同一个事实的另一条来源，且不依赖场景是否被重建。
- **`openAppWhenRun` 而不是 `supportedModes`。** 落选：iOS 26 起前者已 deprecated，后者是同一件事在 SDK 27 上的写法，而本仓
  部署目标是 26.0。

- **把选项文案放进 `aps.alert.body`，让横幅自己说出选项。** 落选：§28.4 的隐私条是硬约束（载荷过苹果的服务器、落在锁屏、进通知
  历史），会话内容一个字都不进载荷，选项也是内容。
- **给每条审批注册一个按 id 分名的动态分类。** 落选：载荷里没有审批 id（§28.4 只有会话 id 与事件名），注册名与载荷名对不上，
  等于要求宿主也认识客户端的命名法。
- **动作带 `.foreground`，点一下就把 App 打开。** 落选：一个能在后台完成、又需要人等它打开界面才生效的决定，是让人多等一次；
  而且这正是本次要消除的那一步。
- **把"拒绝"画成 destructive（红色）。** 落选：§3 里拒绝是**安全**的默认答案，涂红是在说反话。
- **用 `UNTextInputNotificationAction` 覆盖填空提问。** 落选：填空题的答案要经过宿主的答案链与长度判据，横幅上一次文本输入既看不到
  题干也看不到已有选择，且 §28.4 的载荷里没有题面，输入的人不知道自己在答什么。
- **多选也用横幅按钮（每颗给一个标签）。** 落选：一次只能点一颗，点一颗就是替人少选；这正是 `ShortcutQuestion` 那条拒绝的
  理由，两个通道共用一个句子比各写一条更难漂移。
- **动作直接走界面层的 store（`AppModel.store`）。** 落选：一次点击可能把 App 在无屏状态拉起，那一刻闭包还没接上；而且
  [意图跑在 App 进程里、连接有界](../architecture/2026-10-21-deep-links-and-system-entry-points.md) 已经为系统入口定下
  一条自拨自断的路，第二个入口没有理由另开一条。
- **失败也发一条"已送达"的横幅。** 落选：成功时卡片消失、页面上有那行字，第二条横幅只是把一次安静的成功说两遍；失败才有
  无处置放的处境。
- **审批落在"这个会话最新的一条"之外另立规则（例如按到达顺序取第一条）。** 落选：那会与 App 自己画出来的那张卡不是同一张
  （`SessionStore.approval` 取最新），人按了 A 却被记成 B。

## Consequences

- **一次点按会短暂开出第二条 socket**（`IntentRuntime` 自拨），而且发生在 `start()` 里，与 App 自己的连接并行。与通知按钮那条
  已知代价相同：桥按设备记连接，没有“同设备只允许一条”。这一轮没有试图合并它们，因为合并等于把意图运行时塞进启动路径的临界区。
- **90 秒是一道会过期的门**：过期请求被删掉且不补做，宿主不会因为一个超过九十秒的手势被打断。这个窗口从“按下按钮”算起，
  不是从“App 看到它”算起。
- **单测覆盖的形状**（`Remote/Tests/RemoteKitTests/LiveInterruptTests.swift`，17 条）：请求文件的字节与版本、写/读/另一种版本的
  拒绝、没有容器时报错而不是写到别处、90 秒的边界、排空跳过过期项、读不出的文件被丢弃、按 `requestedAt` 的顺序、删完再动
  （因此在动之前容器已经是空的）、以及单主体规则的四条拒绝。**`IntentRuntime.interrupt` 本身仍由编译与 `LiveInterruptDrain`
  的那一行调用证明，不由单测证明**——它在 App target 里，`swift test` 到不了；排空这半边的“交给谁”用既有的测试替身
  （一个记录收到哪些 `sessionID` 的 actor）钉住。
- **从两个会话起没有按钮**：不是回归，是这条规则的上限；实况卡在两个以上会话时仍然是一块玻璃。

- **宿主不补 `aps.category` 时，真机上一颗按钮都不会出现**；这条限制写在缺口一节，且客户端行为逐字节等于今天。
  分类注册、动作分发与决策路径都已在代码里，并且用 `-WhaleSyntheticCategory` / `-WhaleSyntheticPush` 这条 DEBUG 通道
  可以在没有 Apple 推送密钥的前提下（本仓一直没有 `.p8`，见
  [推送只送"有事发生"](../architecture/2026-10-21-push-channel-notification-not-state.md)）走完除 APNs 投递以外的全链路。
  `-WhaleDecisionTap approval|reject|<identifier>` 是同一批 DEBUG 钩子里的第三个：它把一次按钮点击**意味着的东西**
  （标识符解析、运行时拨号、store 的 shipped 路径、帧）跑一遍，唯独不假装自己按到了横幅——平台把点击送进那个
  回调这一步，只有一只真手或一条 UI 用例能证明。
- **一次点击会短暂开出第二条 socket**（`IntentRuntime` 自拨）。与意图那条已知代价相同：桥按设备记连接，没有"同设备只允许一条"。
- **审批按钮落在这台手机记住的那张卡上**：会话里同时等两条审批时，按钮批的是 App 会画给你的那一条（最新）。第二条会在宿主
  再发一次 `approval.request` 时成为新的最新一条，因此同一个人再点一次就能批它。
- **分类集合只在启动与卡片变化时重注册**：一条通知比它的分类早到（App 上次退出时卡片还不在）就没有按钮——那正是今天的行为，
  不是回归。
- **多选答案的粒度仍然是一个 `question.answer` 帧**：多选不再被语音拒绝，但"多题请求"照旧请人回 App（一次答一题，答一题就把
  宿主从等待里放出来，剩下的题在 App 里看得见）。
- **模拟器上的原始记录**：决策路径日志（`docs/evidence/2026-11-01-card3-external-channels/decision-path.log.md`）
  与横幅截图（`docs/evidence/2026-11-01-card3-external-channels/duo-banner.png`）（Duo，2026-11-01）：
  分类注册 → 横幅落地 → 标识符解析 → `approval.resolve` / `question.answer` 分别被宿主接受，逐行贴出。
- **未证明**：真实 APNs 投递（无 `.p8`）、以及**平台把一次点按送进 delegate** 的那一步——跑在 Duo 上时，
  短看（横幅）不把动作暴露给 runner，长看（下拉后的通知列表）要解锁后长按；真机那一侧设备处于锁屏态，
  `devicectl device process launch` 报 `Locked`，锁屏上的横幅既截不到也点不到。这条留给解锁后的同一条用例。
