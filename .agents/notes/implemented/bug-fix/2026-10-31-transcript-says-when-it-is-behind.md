# Agent Note: 行停在半路时，页面自己说

Status: implemented

## Problem

三处隐患都指向同一件事：协议 v1 不补发（[protocol-v1 §5](../../../../docs/protocol-v1.md)），而客户端把「没到」当成了「没有」。

1. **增量基线会被两次重叠的 load 悄悄降级成整份拉取。** `sinceSeq` 此前只在「非 `aligning` 且宿主公告 `session.snapshot.since.v1`」时带上。重叠是真的会发生：一次 `open` 还在等答案时重连落地，或 `gap` 与 `open` 撞在一起。降级本身是对的——两份并发答案无法互相对位（[2026-10-19 增量基线](../architecture/2026-10-19-incremental-snapshot-on-reconnect.md)）——但除了日志里少了一句 `since seq=`，没有任何东西说明这次为什么是整份窗口。真机上读到的就是「这次重连莫名慢了三秒」。
2. **基线没到时，屏幕上有行，页面就没话说，也没有重试入口。** [2026-10-26](../bug-fix/2026-10-26-baseline-that-never-arrived-says-so.md) 补的是空正文那一格（`.failed` + `Try again`）。空正文只是失败的一半：`transcript` 还有行时 `TranscriptRender.body` 一律返回 `.rows`，于是失败只剩一条可 dismiss 的 `errorMessage` 横幅（`ChromeBanners`），没有任何东西能重新拉一次基线，而那些行停在上一次答案落下的位置——页面看上去和「已经是最新」没有区别。协议 §8.3 另有一条明确要求：`snapshot-too-large` 应当带退避重试；此前一次都没重试过。
3. **socket 静默死亡的窗口没有留下痕迹。** 存活性看门狗要等 20 秒静默才判死（`BridgeClient.swift`），这期间 `link.isLive` 仍是 true：宿主在这段里发出的事件既不会被重放，也不会被补发。重连后的 realign 通常能补上它，但有两条路补不上——realign 自己失败，以及「窗口已经滑过这些行」。第二种更糟：答案落地了，行也换了，缺的那段就这么消失，后面的行读起来像紧接其后。

## Decision

**一、把「这次为什么是整份窗口」变成一个值和一行日志。** 新增 `SnapshotCursor.decide(overlappingLoad:hostAnnouncesIncrement:heldSeq:)`（`SessionHistory.swift`），返回 `.since(Int)` 或 `.whole(Withheld)`，三种 `Withheld` 各自带一句人话：`another load was still in flight` / `the host does not announce an increment` / `no baseline is held`。`loadSnapshot` 只读这个结论，并在前两种情况下写一行 `SYNC snapshot(<reason>) asks for the whole window: <原因>`。首开（没有基线可续）刻意不写：那不是退化，是常规路径。

**二、基线没到，页面的行也要说，并给出唯一的重试入口。** 新增 `SessionStore.transcriptGap: TranscriptGap?`，两个成因各自成句（`TranscriptRender.gap(_:)`，纯值，可断言）：

- `.answerDidNotArrive`：这次答案没落地（拒绝、超时、socket 半路消失，或增量对不上前缀）。行保持原样，页面说「The rest of this session did not arrive」，并给 `Try again`。
- `.hostWindowMovedPastRows`：答案**落地了**，但它的窗口从比本机这些行更新的位置开始——中间那段条目从此不在本机，§5 不会补发。页面说「Part of this session is missing」，**不给按钮**：再问一次只会拿回同一个答案。

判定用的是纯函数 `SessionHistory.wholeAnswerBeginsAfter(sinceSeq:oldestRowSeq:)`：整份答案里第一行的 `seq` 比 `sinceSeq + 1` 还新，就证明中间有条目没到。它只判事实不计数：不渲染的持久条目不会变成行，所以「至少缺这些」能证明，「恰好缺 N 条」不能。

**三、`snapshot-too-large` 按 §8.3 退避重试，其余一律不重试。** `SessionHistory.isTransientBaselineRefusal` 只认 `snapshot-too-large`；`SessionStore.baselineAnswer` 在它之后带 `[400ms, 1200ms]` 两次重试，每次重试前重新确认「还是这个会话、链路还活着」，并且尝试次数有上限（一次请求 + 两次重试）。`snapshot-unavailable` 是宿主这一轮没有答案，超时和断连是**链路**而不是窗口——重试它们只是把操作者已经在等的失败拉长，这条取舍沿用 [2026-10-26](../bug-fix/2026-10-26-baseline-that-never-arrived-says-so.md) 否掉「超时自动重试」时的理由。

**四、页面只有一条重试路径。** 新增 `SessionStore.refreshTranscript()`，它就是 `realign(reason: "retry")`：与断线、`seq` 空洞走同一个对齐函数，所以增量、守卫和 gap 状态都是一条路，而不是按钮专属的第二条。页面上那行字与那个按钮来自同一个值（`TranscriptRender.gap`），视图不能再自己发明一个重试。

**五、标记的清除规则随成因不同。** 落地且连续的答案只清掉 `.answerDidNotArrive`（修好了就是修好了）；`.hostWindowMovedPastRows` 一直留到重新打开这个会话——那是唯一同时丢掉「这些行」这件事本身的操作，重新打开时也就不再有任何东西能说它。

## Alternatives considered

**让重叠的 load 真的走增量。** 落选。两个答案都带同一个 `sinceSeq` 时，先落地的那份把游标推走，后落地的那份要么重复行、要么被丢掉——而被丢掉的可能正是**更新**的那份，于是页面停在旧尾巴上，比慢更糟。要安全就得让「第二份」等第一份结算，那会把最坏耗时翻倍（15 s 看门狗 ×2），代价换的是罕见场景下的一次增量。所以守住降级，把它变成可追。

**把重试也用在超时与断连上。** 落选，理由同上（2026-10-26 已论证）：那是链路问题，重试只延长等待；§8.3 点名的是 `snapshot-too-large` 这一种「窗口滑走就自愈」的拒绝。

**把 gap 放在导航条状态页里（`StatusSheet` 已有「事件不会重放」那一行）。** 落选。那一行只在 `aligning` 期间出现、且要一次点击才看得到；缺口是**页面正文**的状态，读者不点任何东西就该看见它。

**把 gap 做成页面顶部的横幅。** 落选。本页有一条既有规则：解释性文字不钉在屏幕顶部（`SessionDetailView` 顶部注释），缺口在「故事停下的地方」，所以在最后一行之后。

**让「窗口滑过去」也有重试按钮。** 落选。重试拿回同一个窗口，按钮只会买来第二次等待和一次假的希望；§5 能做的全部就是说出来。

**下一次落地的答案顺手清掉「窗口滑过去」这个标记。** 落选。增量只延续已经到达的行，够不到它们前面；缺的条目不会因为一次成功而回来，清掉它等于把「缺了就缺了」重新说成「一切正常」。

**失败时清空 pager（历史「有更多」的游标）。** 已被 2026-10-26 否掉，本轮不改：一个没跑完的请求没有资格断言「宿主没有更早的历史」，保留游标是上滑自救那一条路。本轮只把它写进失败日志（`older=offered|closed`），让「为什么脚注还在提供更早的消息」可查。

## Consequences

- **增量退化仍然存在，只是可追。** 重叠场景的字节成本不变（整份窗口 vs 增量）；换来的是日志里一句话，指向三种成因之一。真机日志里 `grep 'asks for the whole window'` 就能回答「这次为什么慢」。
- **`snapshot-too-large` 的最坏耗时增加 1.6 s**（两次重试的等待），换来「窗口滑走后自愈」。重试次数是常量而不是公式，改它只改一个数组。
- **`.hostWindowMovedPastRows` 会一直留在这个页面上**，直到重新打开会话。这是诚实的粘性：缺的那段确实不会再回来。
- **本机没有游标时无法检测窗口空洞**：首开不带 `sinceSeq`，所以「窗口早于本机行」这种情况在首开里不可知，也不会被标记。这是能力边界，不是遗漏。
- **UI 只做了编译级证明**：`TranscriptGapLine`（`SessionDetailView.swift`）与既有 `DSBanner` 的 `.action` / `.notice` 两档组合，未截图、未跑 UI 用例；界面接线：未截图证明。
- **测试**（`Remote/Tests/RemoteKitTests/TranscriptGapTests.swift`，10 个用例）：`SnapshotCursor` 判定表、两次 load 重叠时第二次的 `sinceSeq` 为 `nil` 且日志点名「another load was still in flight」、旧宿主那句、`too-large` 重试两次后落地、一直拒绝时恰好三次且空正文归空态、`snapshot-unavailable` 只问一次、失败修复后有行即标 `.answerDidNotArrive` 且 `refreshTranscript()` 能清掉、窗口滑过标 `.hostWindowMovedPastRows` 且无按钮、该标记在后续增量后仍在而重新打开才消失、两句文案不共用。
- **宿主侧零改动**：只用到 §20 已有的 `mode` / `reset` / `lastSeq` 与 §8.3 已有的拒绝码，信封、方法名、能力名一字未动，`minor` 不变。
