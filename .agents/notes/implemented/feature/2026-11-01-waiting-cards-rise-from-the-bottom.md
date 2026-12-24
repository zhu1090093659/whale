# Agent Note: 等你的卡从底部升起，弹出时机成为设置

Status: implemented

## Problem

用户原话：「这里交互的 UI 做的很垃圾，再怎么说也不应该卡片从上方弹出，一般都是底部弹出吧？」

两张卡原来都不是正文的一行，而是钉在正文上下两条边上的**图层**（`SessionDetailView` 的 `approvalLayer` 与 `questionLayer`）：审批卡压在转录顶端，注释写着 "riding the transcript's top edge"；提问卡浮在转录底端。两者都靠 `.dsCardTransition` 就地出现——0.98 放大加淡入，从卡片自己的顶边长出来，没有任何一条边是屏幕边。

把这个形状写进代码的是两件真实的事，不是随手：

- **F16**（[UI 审阅 2026-10-19](../../../../docs/ui-audit-2026-10-19.md)）：审批卡"插入审批卡会改变 transcript 的 frame"，所以做成 `.overlay(alignment: .top)`，滚动视口的高度不随卡片到达变化。
- **F20**（同一份审阅）：两张待答卡叠加时上面那张的卡头滚出视口只剩正文与 Skip/Answer，所以收回"一次一张 + `questionStackBar`（1 of N + 两个方向）"。

F16/F20 各自只回答了"不要位移"和"一次一张"，没有回答一件事：**一张凭空出现在正文半腰的卡，必须先被找到才谈得上回答它**。屏幕的底边是拇指所在的那条边，也是这个 App 里每一种"需要你决定一下"的surface 已经到达的边（8 个文件用 `.sheet` + `presentationDetents`，[DSSheetScaffold](../../../../ios/App/DesignSystem.swift) 是现成的骨架）。

另有一处缺陷同源：审批卡**没有出口**。它压在顶端直到被决定或两分钟过期，operator 没法先放一放；提问卡只能点它自己的 X 收起，而收起的语义是"宿主还在等，回到转录里那一行去重开"（[提问卡可跳过单题](../../../../.agents/notes/implemented/feature/2026-10-19-question-card-skip-and-dismiss.md)）。同一个"先放一放"，两种卡两种命运，而且都不能靠一条手势完成。

## Decision

**一、两张卡都改成页面底边的 sheet，用 `presentationDetents` 定尺。**

- 审批卡：`DSSheetScaffold(title: "Approval")` 里放 `ApprovalCard`，detent 是**这一张决定的高度**——卡片自己量出来的高度加 sheet 自己的空气（`DS.Space.xxl + DS.Space.l`）。量在 sheet 存在之前完成，所以页面里有一份 `.hidden()` 的同款卡片做尺子（见 Consequences）。（2026-11-01 修正：`a486423` 起这张 sheet 不套 scaffold——大标题一项就吃掉 101.8 pt，是它装不下的原因；头收成一行，detent 改成页面侧卡高 + `approvalHead` + `approvalSheetAir`（24），见 [审批 sheet 只留一行头](../bug-fix/2026-11-01-approval-sheet-heads-one-row.md)。）
- 提问卡：不套 scaffold，卡片自己带着标题与它那一个"收起"（"Close the question card"，语义是"什么都没发"）。detent 是**半屏**——原来交给卡片的 `pageHeight * 0.5` 原数搬过来，只是从"卡片的上限"变成"sheet 的深度"：同一个数，现在 operator 看得见也拖得动。（2026-11-01 修正：detent 只裁不夹，卡片仍需要一个以它为源头的上限，见 [提问卡停在自己的 sheet 里](../bug-fix/2026-11-01-question-card-stays-inside-its-sheet.md)。）多卡时 `questionStackBar`（1 of N + 两个方向）搬进 sheet 的第一行，F20 的结论一字未改。
- 进出场有方向感：sheet 从底边升、按原路落回，配 `.presentationDragIndicator(.visible)`。原来那两种"就地长出"的 `dsCardTransition` 调用从这两处删掉，动画跟着容器走。

**二、弹出时机是一个持久化设置项，默认自动弹。**

`RemoteKit/WaitingCardPreferences.swift`：`Opening` 两个值 `onArrival`（默认）与 `onDemand`，存成 app group 里的一个 JSON 记录（`WaitingCardPreferencesStore`，键 `WhaleWaitingCardPreferences`，与 `NotificationPreferencesStore` 同一个套件与同一个理由）。设置页新增 "Session page" 一段，`DSListFold` 的副标题就是当前答案的句子，展开是两档 `Picker(.segmented)`——与 Delivery 那张分段控件同一形状、同一条写入路径（`update` 读改写成一次调用）。

**三、"同一条决定只自动弹一次"是一条规则，不是一段视图代码。**

`WaitingCardOpener`（同在 `WaitingCardPreferences.swift`）持有"这一页已经开过的卡"，卡的 identity 是线路自己的那一个：审批是 `id`，提问是 `sessionID/callID` 的 `key`，两种前面加命名空间所以不会互相遮蔽。三条语义：一条决定开自己一次；已经开过的卡永远不再自动开（被划走的、被替换的、重发的都算）；审批排在提问前面（审批有 §3 的两分钟，提问没有截止）。`onDemand` 一条都不开，而且**一条都不花**——切回自动弹时那张还在等的卡仍会开一次。

**四、正文留一条 strip，这是"关了还叫得出来"的那条路。**

`waitingStrip` 是 `composer` 列里的一行 `DSBanner(.action)`：说清还有几张在等（"A question is waiting" / "An approval and 3 questions are waiting"），一个动词 "Open"。它在两种取值下都画——自动弹模式下它是"被划走之后还剩什么"，纯 strip 模式下它是唯一的入口——sheet 开着时不画（一个用来打开已经打开的东西的控件不是控件）。它只数**还在栈里的卡**：operator 关掉的提问卡不在里面，那条路仍然是转录里的 `ask_user_question` 行，因为那张卡要回答"重开哪一张"，而只有转录里的那一行是这件事被记下的地方（同一条理由否掉了"输入条上方常驻 chip"）。**这不是被否掉的那个第二重开入口**：它从不让一张已经收起的卡回来。

**五、收起语义各按各自的事实。**

- 提问卡：把 sheet 划走 = 点卡片自己的 X，两者都是 `hideQuestion`——不发任何帧、宿主仍在等、转录那一行是回来的路。手势一个意思只能有一个，两个手势两个意思就是两条规则。
- 审批卡：**不能收起**。"沉默不是同意"（§3），所以它留在账本里、留在 strip 上；唯一被记下的是它已经有过那一次自动弹出。这也正好补上了原来那个"没有出口"的缺陷：现在能先放一放，而且放下的那张还在屏幕上等着。

**六、F16 与 F20 今天各自被如何化解。**

- **F16**：这张卡不再是滚动列的邻居，而是另一层 presentation——列的高度一分不变，所以"插一行会换掉滚动视口高度"这条理由不再适用。列里唯一新增的是那条 strip，而它是一条**控制行**：F25 已经就"一个不能盖住正文的带，是布局行而不是浮层"下过结论，这里沿用同一个结论，代价是输入条区域高出一条（空手时为零）。
- **F20**：一条都没改。"一次一张"仍是"一次一张"，`questionStackBar` 的计数与两枚箭头都还在，只是搬到了 sheet 里；半屏这个上界也还是那个数。变化只是上界从页面算出来的一个数变成了 sheet 自己的 detent。
- 审批卡的新 detent 不再"盖住最旧的一行"（那是 F16 当时的做法），而是把卡片完整地摆出来——顺带解决了"卡片被读到一半就过期"这一类。

**七、既有行为一条不丢（逐条对应这次改动）。**

- 多卡 1 of 2 / 2 of 2：`questionStackBar` 原样搬进 sheet；`questionStackIndex` 的一处夹取（`presentedQuestionIndex`）被抽出来给"哪张在屏幕上"这一个问题复用。
- `pendingAnswerKey` 点名重开：`revealLinkedQuestion` 先按原逻辑把卡带到栈首（必要时 `reopenHiddenQuestions` 重开一张收起的），再打开 sheet，并把这张记为"已经露过面"。收件箱（`PendingInbox` 的一行）落地与通知动作落地都走这条路，所以两条一起保住；点名的那张若已经在这一页的 sheet 上，栈移过去、键就地花掉，不会在 sheet 落下后再开一次。
- 审批过期：卡片离开账本 → `waitingCardsChanged` 发现这一页没有审批了 → sheet 自己落下、strip 自己消失，不留一张空 sheet。
- 回合沉默卡（`TurnWatchText` 的那条 `DSBanner`）与转录缺口行（`TranscriptGapLine`）：两者都是转录里的内容行，而**现在没有任何东西压在转录上**了——它们的可达性比改之前只会更好。
- 一次只present 一个面：`pageIsPresenting` 把这张页面上七种既有 sheet 与本 sheet 一起看住，被让掉的卡在那一面关掉时由 `onChange` 再问一次（`pendingAnswerKey` 优先）。

## Alternatives considered

- **只把图层挪到底边（浮在输入条上面）**：改动最小，几何沿用。落选：它盖住的正是最新的一行与输入条本身（提问卡原来盖的就是这一块，那正是它被抱怨的形状之一）；而且浮层没有"划走"这回事，要"先放一放再叫回来"就得另造手势与另一层状态，比 sheet 贵。
- **`fullScreenCover`**：方向感最强。落选：为一行决定占满整屏，且没有半屏可退，提问卡"可到半屏"这条就没了。
- **自己画一个底部面板**（底边过渡 + 拖拽手势）**而不是 `.sheet`**：完全可控。落选：本仓 8 个文件已经用 `.sheet` + `presentationDetents`，`DSSheetScaffold` 是现成骨架；手搓一个是第二套滚动/收放/焦点契约（KFL L2 手工原语）。
- **strip 只在 `onDemand` 下画**：自动弹模式下显得更干净。落选：被划走的卡就没有入口了，而"关了还叫得出来"是一条硬要求；同一行只在一种取值下存在的入口，等于让"卡去哪了"取决于一个设置。
- **在 strip 上给收起的提问卡第二个重开入口**：落选，这条与 [提问卡可跳过单题](../../../../.agents/notes/implemented/feature/2026-10-19-question-card-skip-and-dismiss.md) 里否掉的那条是同一条理由——重开要回答"重开哪一张"，线路给不出精确答案，只有转录里那一行是这件事被记下的地方。
- **把"已经自动弹过"也落盘**：重启后同一条决定不再弹。落选：一次自动弹出是"这一页来过一次"的性质，重启是一次新的到达；落盘还要一套与卡片生命周期绑定的清理规则，换来的行为没有人能一句话说出来。落盘的是 operator 的选择，不是页码。
- **审批也用 `presentationSizing(.fitted)` 而不是量出来的 `.height` detent**：少一份隐藏的尺子。落选：本轮的验收写的是 `presentationDetents`，且"一张决定高"就是一个 detent 值；fitted 会让一段长 summary 无上界地把 sheet 长高。
- **给审批 sheet 的标题加 `.navigationBarTitleDisplayMode(.inline)`**：一张决定高的 sheet 里，大标题吃掉三分之一。落选（本轮不选）：`DSSheetScaffold` 在别的 sheet 里就是大标题（实测 "Background jobs" 同一号），一个组件两种标题尺度就是两套契约；这张 sheet 的尺子已经贴着卡片，大标题是这套 sheet 语法的一部分。

## Consequences

- **输入条区域在有待答卡时高出一行**（strip），没有待答卡时为零。代价是转录视口少一条 strip 的高度；换来的是"还有东西在等你"这件事在正文里始终有一句话。
- **页面里有一份 `.hidden()` 的审批卡**做尺子：它参与布局、不画、不接收触摸、不进读屏。代价是这张卡的内容被排版两次（五个文本加两个按钮），换来的是 detent 在 sheet 出现之前就是准确的——实测一段 5 行 summary 的审批会让 sheet 自己长高（截图 A4），一行 summary 时 sheet 停在页面高度的 34%（截图 A2）。
- **自动弹的记忆活在这一页里**：离开会话再进来，仍在等的那张会再弹一次。这是"一次到达"的读法，不是遗漏；真要跨页记住就得落盘，而落盘的代价见上面的备选。
- **审批卡在屏幕上时是模态的**：输入条被盖住，strip 也点不到。这是对的——一个决定在你面前时，这就是这一页此刻唯一的事；决定或放下之后一切回来。
- **验证**（2026-11-01，Duo 模拟器 `7FF35C34-5E51-40DF-8A6D-A5B52CE8C477`，宿主是本机的一份协议 fixture：它只服务 `hello`/`session.list`/`session.titles`/`session.snapshot` 与两种卡片帧，另有一个 `/push` 端点按需再发一条 `approval.request` 或 `question.request`）：
  - 单测：`WaitingCardPreferencesTests` 16 条全过（偏好持久化、默认值、坏 blob 与缺键回退、两种取值往返、`update` 写穿，以及 `WaitingCardOpener` 的九条判定）。整套 `swift test` 为 1628 tests / 209 suites 通过。
  - 审批卡从底边升起：录屏抽帧的进场中途与落定各一张（中途那张的卡片底部仍被屏幕下缘切掉），落定时 sheet 高 347 pt / 页面 1017 pt = 34%；把 summary 换成五行后 sheet 自己长高（detent 是量出来的，不是常数）。
  - 提问卡半屏、栈在 sheet 内：`Waiting on you 1 of 3` 与点名到第二张后的 `2 of 3` 各一张，两枚 chevron 在后者两个方向都可用。
  - 自动弹语义（默认取值）：新的一条 `approval.request` → 升起；窗口过去后重绘一次 → sheet 自己落下；**同一条** `id` 再宣告 → 只有 strip，没有 sheet；**新的一条** `id` → 再升起。
  - 纯 strip 取值：同一个会话开着，一条卡都没弹，strip 写 `3 questions are waiting`；按名字点名一张后 sheet 才升起（`whale://answer` 那条路）。
  - 设置项两种取值各一张：`Opens once as each card arrives` 与 `A strip on the page; tap it to open`，且取值是真从盘上读的（写进 app group 的记录被新进程读到）。
  - **未证明**：(a) 两条手势——"把 sheet 划走"与"点 strip 上的 Open"。这台机器上模拟器是 headless 起的：Xcode 27 没有 Simulator.app，DeviceHub 进程没有窗口，`simctl` 不提供输入注入，而"新文件只放 RemoteKit 与 Tests"这条边界不允许新增 UI 用例文件。手势之后的行为由单测（`WaitingCardOpener.dismiss`）与代码兜住，但没有一次真实手势的证据。(b) 关闭过的提问卡由 `pendingAnswerKey` 重开：`reopenHiddenQuestions` 那段代码未改，重开分支由既有的 `QuestionCardStateTests` 覆盖，本轮只补了"重开之后打开 sheet"的一行，没有新的设备级证据。(c) 窄屏（375 pt 一类）没有证据——本会话只有 Duo 这一块屏。
