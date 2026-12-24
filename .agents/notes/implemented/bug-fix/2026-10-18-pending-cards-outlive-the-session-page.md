# Agent Note: 待答卡不再随会话页消失

Status: implemented

> 修订（2026-10-18 补做）：本记录第一轮落地的结论是「待答卡不落盘」，判据是「重连会重放，落盘冗余」。该判据已被推翻，现行实现改为**落盘并在 App 重启后恢复**——原因与设计见下面的「5. 待答卡落盘」，Alternatives 里「把卡落盘，重启后恢复」那一条据此改写，[protocol-v1 §19.5](../../../../docs/protocol-v1.md) 里「不在客户端侧落盘」同步改为落盘。历史结论保留在下面，不删不改写，只在被推翻处标出。

## Problem

宿主在等一个答案，手机的会话页却已经空了。用户在会话 A 收到提问或工具审批，返回名册、又点进会话 B，再切回 A——卡不见了，而宿主那边的 `ask_user_question` 或审批还挂着。App 还活着、socket 也没断，只是这一页过去的东西被当成"上一页的状态"扔了。

三处一起造成，缺一不可：

- `questions` 虽按 `sessionID`+`callId` 收着，但 `open(sessionID:)` 里有一句 `questions.removeAll { $0.sessionID != sessionID }`，`closeSession()` 里直接 `questions = []`。这两句就是旧决定"提问只属于当前开着的会话"（[把宿主的提问接到手机上作答](../architecture/2026-10-17-questions-over-the-phone.md) 那一轮落下的注释）的代码形态。
- `approval` 是**单一槽位**：`open` 与 `closeSession` 都把它置 nil，第二条 `approval.request` 直接覆盖第一条。
- 桥端不补发：`question.request` 的重放只发生在**新连接**的 hello 之后（[protocol-v1 §11.1](../../../../docs/protocol-v1.md) 没有"查询待答问题"的方法），切会话不触发重放。审批同理，桥端审批超时是宿主侧 120 秒（`<dsh-web>/packages/dsh-remote-bridge/src/core/approvals.ts` 的 `APPROVAL_TIMEOUT_MS`），并且只有声明了能力名的连接才拿得到重放。

所以"离开会话页"这个动作在旧实现里等于**丢弃一张宿主仍在等待的卡**，而没有任何一方会把它送回来。

## Decision

### 1. 提问：不在会话切换时清空

删掉 `open` 的 `removeAll` 与 `closeSession` 的 `questions = []`。列表本来就以 `sessionID/callId` 为键、同一 `callId` 就地更新，跨会话并存是它的自然状态。会话页自己按 `sessionID` 过滤（[SessionDetailView](../../../../ios/App/SessionDetailView.swift) 的 `waitingQuestions`，2026-11-01 起这张卡的图层叫 `questionSheet`），所以保留不会让 A 的问题画在 B 上。

`settled` 的语义一个字没动：收到的 `question.request` 若 `state == settled` 仍然移除那一张，且只移除那一张。

### 2. 审批：从单一槽位改成按 id 键控的列表

- 账本 `pendingApprovals` 存 `(prompt, arrivedAt)`，按 `id` 就地更新；同一 id 再公告只改内容、不改到达时刻——重公告不是"宿主刚开始等"的新消息，让它重置时钟等于给操作者一个宿主早已关掉的窗口。
- 对外仍是 `approval: ApprovalPrompt?`，但改成**按当前选中会话求值的计算属性**：取该会话里最新一张未过期的卡。因此 `SessionDetailView` 与 `approvalPresent` 一行都不用改，`approval?.sessionID == sessionID` 的既有写法继续成立。
- 失效判定用「到达时刻 + 120 秒」，依据是 [protocol-v1 §3](../../../../docs/protocol-v1.md) 的那句"无人应答的请求两分钟后按 `unavailable` 处理，harness 视为拒绝"。时钟通过 `SessionStore(now:)` 注入，测试移动假时钟，不睡真实时间。
- 读取时**只判定不删除**：`approval` 的 getter 过滤过期条目，物理移除发生在下一次写账本（`applyApprovalRequest`）与会话打开（`open`）。理由见备选一栏。时间只判一次、没有轮询、没有到期 Task。
- 作答照旧是**乐观清空**：卡在帧发出去之前就离开账本。拒绝（`approval-unknown` 包含在内）说明宿主早已结算或早已超时，两种情况都没有"还需要在这里决定"的东西，所以不把卡放回去；只有这一个 id 离开，别的会话的卡不连带。

### 3. 声明 `approvals.v1`：跨仓契约的一端

桥端新增能力名 `approvals.v1`，语义只有一条：**连接在 hello 里声明它之后，bridge 把仍未结算的 `approval.request` 重放给它**。手机不声明，重放永不触发，跨会话保留就只能在 app 存活期内生效、失去重连恢复。

方向是单向的：**手机声明，桥重放**。能力名是公告不是协商，也不在桥端 `SERVED_CAPABILITIES` 里登记。三个事实写进了 [ProtocolV1](../../../../ios/Sources/RemoteKit/ProtocolV1.swift) 的注释：桥端对未知能力名容忍（`capabilitiesOf` 只挑字符串，未知名字不影响握手），所以老 bridge 不受影响；声明只影响「第二次送达」，首次 `approval.request` 广播对任何已配对连接照旧；重放不会延长宿主那 120 秒，wire 上也没有 `expiresAt`。

追加在 `clientCapabilities` 末尾，沿用既有约定（新键追加、既有位置不动）。合并 main 时 §17 的 `agents.v1` 先占它原有的槽位，`approvals.v1` 排在它之后，于是合并后的尾部是 `session.deep-history.v1`、`agents.v1`、`approvals.v1`，更早的位置一个都没动。冻结的 hello 帧断言随之改成这份完整的十一项有序数组：`QuestionsTests` 一处、`EnvelopeTests` 两处、`DeepHistoryTests` 一处、`PendingCardRetentionTests` 一处；`DeepHistoryTests` 与 `AgentChannelTests` 里"谁是最后一个"的位置断言也按新顺序重写（`agents.v1` 现在是倒数第二，`approvals.v1` 是最后一个）。

契约文本在 [protocol-v1 §19](../../../../docs/protocol-v1.md)（§3 补了一条"首次送达不受能力名限制"）。§19.3 的三条与这里的决定一一对应：切换会话不触发任何重放、只重放仍可作答的认领、重放不改宿主 deadline 因而一张被重放的卡可能只剩很短的命。

### 4. 为了能测，把事件折叠点开成 internal

`apply(seq:topic:payload:)` 由 private 改成 internal，理由与 `adoptLink` 相同：这条折叠路径本来只跑在 socket 循环里，测试拿不到帧就证明不了帧的效果。`heldApprovalIDs` 是账本自身的只读事实，internal，供"过期条目真的被删掉而不只是被藏起来"这一类断言使用；页面永远只问 `approval`。

### 5. 待答卡落盘：进程内保留只覆盖「App 还活着」（2026-10-18 补做）

上一轮的结论是「不落盘」，判据是「重连会重放，落盘冗余」。这条判据不完整，本轮推翻它：

- 桥端 `hub.detach()`（`<dsh-web>/packages/dsh-remote-bridge/src/core/hub.ts:133-145`）在**最后一个已配对连接离开时立刻**执行 `approvals.abandonAll()` 与 `questions.withdrawAll()`，没有宽限期。
- 单手机是常态，于是 socket 一断（App 被杀、被挂起久到掉线）认领当场撤销；重连时 `replayQuestions` / `replayApprovals` 已经无物可放。
- 进程内保留只覆盖「App 与 socket 都活着、只是换了页面」。用户最初要的是「App 重启后卡还在」，那一半只有落盘能覆盖。

**存哪**：`TranscriptCache` 这条既有 SQLite 上加一张表 `pending_card(kind, key, savedAt, payload)`，`CREATE TABLE IF NOT EXISTS`，与 transcript 同库同连接、同一套 in-memory 初始化，不引新依赖、不改文件名。提问行存 `question.request` 的**原始帧**，恢复时走同一个 `Questions.parseRequest` 与同一个折叠，恢复出来的卡与线上来的卡不可能长得不一样；审批行存 `(id, sessionID, summary, toolName, arrivedAt)`，`arrivedAt` 是手机侧的到达时刻，不是在启动时重算的。

**写入与删除**：

- 提问：任何一次折叠（`open` / `continued` 更新）都写库；`settled` 帧、作答成功、作答返回 `question-unknown` 三处删库。恢复不设额外时效——提问没有 deadline，卡上已有 state 文案。
- 审批：写入带到达时刻；恢复按「到达 + 120 秒」（`SessionStore.approvalTimeout`）过滤，过期的不恢复，并且**把行删掉**，而不是留着让下一次启动再判一遍。同一 id 就地更新且不重置到达时刻：写库是 upsert，`savedAt` 不动，`arrivedAt` 取内存账本里已有的那个。
- 连接重建（`adoptLink` 变 live）不清已恢复的卡：重放可能对同一 key 再公告一次，按既有「就地更新」处理。
- `unpair()` 是唯一该清的转换：内存与库一起清，并且 `await` 到写完才返回。

**恢复接入点**：`SessionStore.start()`，即「store 已构造、socket 还没拨」那一刻——先读库、折叠进账本，再 `client.start()`。顺序反过来会让恢复盖掉期间刚作答的卡；先恢复则重放落在已有卡片上，走的正是「就地更新」。读库在 `offMainActor`，过期行的删除这一步 `await` 完成（启动路径，不是折叠热路径）。

**写入不阻塞折叠**：沿用 `persistCache` 的口径——detached、失败丢弃，写不进去不算会话失败。不同的一点是写入**串行成链**（每次写 `await` 上一次），否则 `settled` 的删除可能先于产生这一行的公告落盘；链上只留最新一个 Task，长度有界。`flushCardWrites()` 是 internal 的观测点，App 从不等待它。

**恢复出来的卡可能是「僵尸卡」**：宿主早已释放认领的卡不会因为被恢复而复活，作答会拿到 `question-unknown` / `approval-unknown`——那正是唯一结算证据，按既有语义移除即可。本轮**没有**为它新造任何 UI 或状态。

**顺带修掉一个既有缺陷**：`TranscriptCache.execute` 原先只接受 `SQLITE_DONE`，而 `PRAGMA journal_mode = WAL` 会返回一行；于是**每一个文件型缓存初始化都抛错**，`makeDefault()` 一直返回 nil——App 从来没有真正写出过 transcript 缓存（`AppModel.cacheMeta` 读的是 `LaunchCache`，所以这个死法在设置页看不出来）。新增用例第一次打开文件库就撞出 `another row available`，而本轮落盘功能完全依赖这条 init，所以就地改成 `ROW` 与 `DONE` 都算成功。

### 6. 卡与浮动滚动控件共用一条带：把卡的层级放到控件下面（2026-10-18 补做）

落盘让"卡"从"当前这一轮才有"变成"每次打开都可能有"，于是把一个一直存在、却没人踩到的重叠暴露出来：`testJumpToLatestAppearsAboveAndReturns` 在**同一套 fixture、同一台模拟器**上，main（`0abcd29`）通过、本分支失败。

- 现象：上滑两次后"Jump to the latest"出现；点它，10 秒后按钮还在。
- 证据（失败时 XCUITest 导出的无障碍树，帧坐标）：卡片自己的作答行 `Answer` 在 `{{28.0, 614.7}, {78.3, 44.0}}`，而 `chevron.down`/`Jump to the latest` 在 `{{334.0, 614.7}, {52.0, 52.0}}`——**同一 y 带**；卡片宽到页面边缘且画在控件之上，于是合成点击落在卡片的留白上，按钮的动作根本没跑。
- 归因的 A/B：跑 `testARowStaysWholeWhenTheHostIsOlder`（预热缓存但**不留卡**）再跑该用例 → 通过；跑 `testALiveQuestionOffersItsOptionsOnThePhone`（留下种子卡）再跑 → 失败。日志里两次都是 `CACHE painted 34 rows`，差别只有 `CACHE pending cards restored: 1 question(s)`，所以诱因是**恢复出来的卡**，不是缓存本身。
- 决定：`questionLayer` 从"贴在 `transcript` 外层"挪进 `transcript`，紧挨在 `floatingControls` 之前——几何不变（两者都贴同一个下缘），只是控件浮在卡片之上。卡片自己的动作在带的左侧（`Answer` 停在 x=28），chevron 在右侧，因此抬高层级不遮挡卡片上的任何东西。（2026-11-01 起这张卡不再是 `transcript` 的图层而是底部 sheet，那条带不再存在，见 [等你的卡从底部升起](../feature/2026-11-01-waiting-cards-rise-from-the-bottom.md)。）
- 这不是给测试让路：无障碍树里明明有一个可点、可聚焦的"Jump to the latest"，拇指却点不到，是真实的可用性缺陷；落盘只是让它从"偶发"变成"日常"。

## Alternatives considered

- **让桥按会话重放提问**：切会话不是连接事件，桥端没有"这个客户端现在看哪个会话"的信号（hello 之后没有 presence 帧），要做得先改协议——本轮不改协议。落选。
- **在客户端定时器里删过期审批**：与"不轮询"直接冲突，且到期 Task 需要随卡取消的一整套簿记，换来的只是"卡片自己消失"的观感；读取时判定已经保证了不再渲染。落选。
- **读取时就地物理删除（getter 里 prune）**：读发生在 SwiftUI 的 body 求值里，在视图求值中改被观察的状态会多触发一轮更新，属于能不碰就不碰的一类。改成"读只判定，写才删"，过期条目最迟在下一次事件或下一次 open 时消失，UI 早就不会再画它。落选。
- **用 `QuestionRequest.expiresAt` 判审批失效**：审批帧根本没有这个字段，`expiresAt` 只属于 timed 提问；拿它当审批的 deadline 就是把一个协议没有的事实编出来。落选。
- **把卡落盘，重启后恢复**：第一轮落选，理由是「用户已明确不落盘」加「宿主侧的等待在两分钟后就不存在了，写下去的多半是过期卡」。两条都不成立：需求方要的正是 App 重启后卡还在；审批的两分钟只该把过期卡挡在恢复之外（过期即删），而提问根本没有 deadline。更关键的是当时漏掉的一条——认领随最后一个连接立刻撤销（`hub.detach` 无宽限），重连无物可放，所以进程内保留连「挂起久到掉线」这一半都覆盖不了。**改为落盘**，见 Decision 5。
- **保留"单一槽位"，只把它从 closeSession 的清理里摘出来**：能修好症状的一半，但同一会话里两个工具同时等审批时仍会互相覆盖，而且"按 id 就地更新"正是桥端重放的形状。落选。
- **让视图自己按 `sessionID` 再复制一份审批列表**：那等于把状态挪进视图，卡片在页面重建时会丢，正是本次要修的那种失败。落选。

## Consequences

- **推翻了哪个决定**：`questions`/`approval` 不再"只属于当前开着的会话"。放弃两件事：一是 **store 层不再保证每张卡都属于当前页面**——跨会话并存以后，正确性落在每个读者身上（会话页按 `sessionID` 过滤），将来新增的读者必须自己过滤；二是**单一槽位的"最后写入者获胜"**——同一会话里多张审批现在都留着，答掉最新一张后会出现上一张，可答性是靠 120 秒窗口兜住的，不靠"只剩一张"。
- 一张被重放的审批卡可能只剩很短的命：桥不延长宿主 deadline，手机从**到达时刻**起算 120 秒，因此重放卡在手机上看起来比宿主实际剩余时间更长。点下去如果宿主已经超时，回来的是 `approval-unknown`，卡已经乐观清空、状态条写明 `approval.resolve` 失败——不会留下一张点了没反应的卡，也不会假装答上了。
- 审批卡"到期"不会自己从屏幕上消失：没有定时器，过期只在视图因为别的原因重绘时才被过滤掉。这是本轮明确接受的代价（见备选一栏）。
- **App 从这一版起真的会写 transcript 缓存**：`makeDefault()` 此前恒为 nil（见 Decision 5 末段），修掉 pragma 之后文件库才第一次打开成功。副作用是 `Caches` 目录里开始出现 `dsh-remote/transcripts-v3.sqlite` 与其 `-wal`/`-shm`，以及同库里的 `pending_card` 表。
- **浮动控件现在浮在卡片之上**：两者贴在 transcript 的同一个下缘，卡片画在控件下面以后，chevron 会落在卡片那一行的右侧留白上（卡片动作都在左侧，不遮内容）。代价是"卡片出现时滚动控件仍然可点"这一条不再由布局巧合保证，而是由 `.overlay` 的先后顺序保证——以后谁把 `questionLayer` 挪回外层，这个缺陷会原样回来，所以代码里那两处注释写的是顺序而不只是位置。（这条约束已随底部 sheet 失效：卡片不再与滚动控件共处一个下缘，见 [等你的卡从底部升起](../feature/2026-11-01-waiting-cards-rise-from-the-bottom.md)。）
- **僵尸卡没有新 UI**：恢复出来的卡若已被宿主释放，作答拿到 `question-unknown` / `approval-unknown`，按既有语义移除，不造第二种状态、不加"这张卡可能已失效"的提示。
- 未做：真宿主端到端（桥要重新构建重启，宿主一个真实审批 + 一次重连）。杀进程重开已补到设备级（见下一条），但只覆盖提问：审批卡的恢复仍只有单元测试，UI 用例要等真实时钟才测得出"过期不恢复"。
- 验证：`cd Remote && xcrun swift test` 411 用例 / 52 套件全绿（第一轮收尾时 400 / 51，本轮新增 11 条，均在 [PendingCardPersistenceTests](../../../../ios/Tests/RemoteKitTests/PendingCardPersistenceTests.swift)；第一轮的 13 条在 [PendingCardRetentionTests](../../../../ios/Tests/RemoteKitTests/PendingCardRetentionTests.swift)）。
- 验证（合并 main 后，2026-10-18）：同一条命令为 **429 用例 / 55 套件全绿**。main 侧带来的 18 条与这一侧的用例同跑：`AgentChannelTests` 9 条（套件 `Agent channel (§17)`）、`RosterReadTests` 3 条（套件 `roster reads`）、`LaunchCacheTests` 6 条；本文档的 411 条一条没少。
- 验证（设备级，2026-10-18 补做）：`ComposerUITests/PendingCardRelaunchUITests.testAPendingCardOutlivesTheProcessThatHeldIt` 在模拟器 `Wordbook Demo`（`F33B4199-BBA4-429C-961F-037FA0BD038D`，iOS 27.0）实跑通过，23.1 s——第一次启动带 `-WhaleQuestion 1` 让卡经 `applyQuestionRequest` 落库，`app.terminate()` 之后第二次启动**不带**种子参数，卡仍在且选项点得动；第二次启动自己的日志是 `CACHE pending cards restored: 1 question(s), 0 approval(s)`，没有新的 `AUTO question seeded` 行，同库的 `pending_card` 表里就是那行原始 `question.request`。把 `restorePendingCards` 临时改成空操作再跑，同一条用例在第二次启动的等待处失败，说明它测的是恢复而不是渲染。
