# Agent Note: 基线没到时，正文必须自己说一句话

Status: implemented

## Problem

真机现场：从通知点开一个会话，页面正文**全空**，只有一条横幅 `This session did not open / session.snapshot timed out`。

机制是三件事叠起来：

1. `open(sessionID:)` 先把 `transcript` 清空（SessionStore.swift:2107），缓存命中才提前画行，未命中就一直是空的。
2. 快照失败落到的状态恰好是 `(.unavailable, historyExplanation == nil, transcript == [])`：普通超时既不是 `isUnreadableHistory` 的码，名册也没说这是子会话，所以两处解释都不写（:4670-4691）。
3. 正文原来用三个互斥的 `if` 决定空态，前置分别是 `.ready`、`explanation != nil`、`.loading`（SessionDetailView.swift:959/968/976）。三支全不成立，于是**一个字都不画**——"空白"不是渲染坏，是这一格没人负责。

而且它会自我延续：失败的首开不写 TranscriptCache（`!transcript.isEmpty` 前置），失败分支又把 `pager` 清零（原 :4656），上滑自救的路也断了；`realign` 只有 seq 空洞与重连两个入口，超时本身不触发任何重试。

## Decision

- **状态按"有没有解释"一分为二**：`HistoryStatus.failed` = 基线没到、且本页没有任何解释；`.unavailable` 收窄为"基线没到、但能解释"（宿主的 unreadable-history 码，或名册说这是子会话）。解释本身仍是 `historyExplanation`，视图只读 status，解释只作 `.unreadable(String)` 的载荷。
- **失败的请求不许替宿主做断言**：删掉清零 `pager` 的那一句。`hasMore: false` 是对"宿主没有更多历史"的声明，一个没跑完的请求没有资格说这句话；首开原本就被 `resetHistory` 关着，所以删掉它不改变首开行为，却修好了 realign 失败时抹掉活游标的问题。
- **把"空正文画什么"从视图里搬出来**：新增 `TranscriptRender`（照 `RosterRender` 的既有做法），`body(rowCount:status:explanation:emptyByDesign:)` 是一次全序 switch，产出 `.rows` 或五种空态之一。视图只剩一个 switch，编译器看得见分支缺口；单测也因此能断言这条状态机。`.unavailable` 带解释是 `.unreadable`，不带解释**也**归 `.didNotArrive`——一个没有解释的失败，不管 store 当时把它记在哪个名字下，都是一句话加一个重试。
- **视图新增空态**：`This session's history did not arrive` + `Try again`（`accessibilityIdentifier("transcript-unavailable")`）。按钮调用页面自己 `.task(id:)` 用的那个 `model.store.open(sessionID:)`，因此仍穿过 `openInFlightSessionID` 与 `aligning` 两道守卫；页面没有第二条 opener，这也是 `AppModel` 只有页面一个 opener 的原因。

## Alternatives considered

**只在视图里补一个条件**（`transcript.isEmpty && status == .unavailable`）。能修这一格，但判定仍散在视图里，下一个状态再加就再漏一格；而且它无法被单测断言。

**把超时也写进 `historyExplanation`**。借"不可读"的既有文案最省事，但那是把一个临时失败说成"这个会话没有历史可读"——假话，且会让重试按钮与解释自相矛盾。

**超时自动重试一次**。能自愈，但要处理重复基线（`openInFlightSessionID` 与 `aligning` 两道守卫就是为"两份 500 KB 基线互相 reset"设的），且会把真死的链路拖得更久。另案。

**超时后降级到 `session.history` 分页把页面填上**。恢复能力最强，但同一个超大会话的 history 也可能超时，两条方法并发落行还要加 `historySessionID` 守卫。另案。

**把固定的 15 s 看门狗改成按方法/页预算伸缩**。方向对，但天花板约 19 s：再高会被 20 s 的存活性看门狗先砍成 `disconnected`。另案。

## Consequences

- 会话仍可能打不开，但页面不再空白，且有一个明确、可点的出路；横幅与空态不重复——横幅说请求失败，空态说正文此刻没有什么。
- 已知小毛病（未修，本轮边界外）：链路断着时按重试，`open` 会先置 `.loading`，而 `loadSnapshot` 的 `guard link.isLive` 直接返回，页面停在"正在读取…"，直到重连触发 `realign` 才自愈。有字、不是空白，但那句话在链路断时是假话。
- 证据缺口：`pager` 保留没有单测——只有 gap/reconnect 的 realign 才可能带着活游标进失败分支，而这两条入口在单测里没有 socket 可走。
- 本轮只有编译与单测证据（1177 tests / 160 suites），真机与视觉未验。
- 用户最早报的"滑动一下就出现"与这条无关：超时后 pager 已清零、手势救不回，那是另一条现象（最可能在 `.loading` 空态的布局/滚动时机），另立题。
- **2026-10-31 收掉本轮留下的两处**（见 [新记录](2026-10-31-transcript-says-when-it-is-behind.md)）：`snapshot-too-large` 现在按协议 §8.3 带退避重试（两次），"基线没到但屏幕上有行"那一格也有了自己的页面状态与重试入口（`SessionStore.transcriptGap` + `refreshTranscript()`），行不再只能靠一条可 dismiss 的横幅报告。超时仍然不自动重试——那是本记录否掉的备选，保持。
