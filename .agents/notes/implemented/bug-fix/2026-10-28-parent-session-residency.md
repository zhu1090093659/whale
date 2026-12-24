# Agent Note: 返回父会话后内容停在被覆盖那一刻

Status: implemented

## Problem

从话题线程（或任何子会话）返回父会话后，父会话的转写停在"被覆盖那一刻"，之后宿主写进父会话的内容永远不再出现（用户 2026-10-27 报告；症状看上去正好停在转写末尾那张 topic thread 头卡之后）。两处缺陷叠加：

1. **父会话的增量被静默丢弃。** store 只认当前选中会话，子页在屏期间父会话的 `session.delta` 照常到达，却在一句 `guard payload["sessionId"] == selectedSessionID else { return }` 里被扔掉，连日志都没有。协议不做补发（[protocol-v1 §5](../../../../docs/protocol-v1.md)），丢掉的行没有任何东西能补回来。
2. **返回时那次"重新拉基线"拉回的是旧窗口。** pop 回父页时 `.task(id:)` 确实会重跑并调 `open`，但桥对同一条连接上已持有的会话不会重开订阅：`session.snapshot` 只是等待该订阅的**首帧**（`dsh-remote-bridge` 的 `#ensureSubscription` / `#awaitOpening`）。因此第二次快照返回的是页面首次打开时的窗口，比页面离开前还旧；客户端再按"整份基线优先"覆盖，页面就回退了。

## Decision

**父会话常驻内存，返回即所见；不重新要基线。**

- store 从"只持有选中会话"改为"选中会话 + 最多一个 residency"：`PageState` 值类型打包一页的全部绘制状态，`ResidentSession` 记它连同"它被画在哪条流上"（`followGeneration`）。
- 子页在屏期间，父会话的帧走**同一条** delta 渲染路径（`foldResident` 借字段 → `foldSessionDelta` → 装回），渲染实现仍只有一份；折叠是同步的，中间没有挂起点，所以当前页的行、游标与 turn 状态不会被移动。
- `open` 命中可续的 residency 时直接 install，**不发 `session.snapshot`**：那份旧窗口既没人要，也没有机会截断活页面。
- 掉线即 `followGeneration &+= 1` 并丢弃 residency：行只延续它被画上的那条流，重连后必须走整份基线（新连接的订阅是新的，桥会给正确窗口）。
- 未命中 residency 的帧不再静默：留一条带会话 id 尾 8 位与当前会话的日志。

## Alternatives considered

- **按会话持有一组 state（把单值字段全改字典）**。被否：改动面最大、观察抖动、内存无界要 LRU，而且仍不能补"丢掉的那段"——真正的问题是丢帧与旧窗口，不是状态槽位不够。
- **连接级多订阅 + 每会话渲染**。协议与桥本来就支持一条连接跟随多个会话，被否的理由同上：多订阅只解决"能收到"，不解决"收到了却扔掉"。
- **改桥允许重开订阅（`reset:true`）**。被否（本次范围外）：需要动 `dsh-remote-bridge`、加能力名、拆桥自测；客户端常驻之后这条路径不再是必需。
- **返回时带 `sinceSeq` 追平。** 被否：桥的增量答案落在同一条订阅的历史上，而客户端这次要的不是"补一段"，是"别丢"；带游标还会改掉"首次打开不带游标"的既有契约。
- **只给父页加一层缓存并重画。** 被否：缓存是离开时的水位，重画等于把用户送回那一刻，问题原样保留。

## Consequences

- 单会话前提变成"一页 + 一个 residency"，`closeSession` 先按归属清自己的 residency；原有归属守卫与晚到基线守卫一字未动。
- 已知限制，都是取舍而非遗漏：①被 `closeSession` 清掉的子页 residency，再进入该子会话仍会拿到桥的旧窗口（客户端无法重开订阅）；②恢复时已展开的 subagent 线程保留既有行但不再接新回复，折叠再展开即重新订阅；③一次性提示（`errorMessage` 等）不进 `PageState`，与改动前一致。
- 不变量由 `Remote/Tests/RemoteKitTests/ResidentSessionTests.swift` 钉住：折叠不污染当前页、恢复不发请求、只留一个 residency、重连必然重问、告别只清自己的。
- 真机侧的判定键：`SYNC resident stashed` / `SYNC resident restored` / `EVENT resident folded` / `EVENT delta for … ignored`，以及"pop 之后没有第二次 `session.snapshot`"。

## Evidence

- 单测：`Remote/Tests/RemoteKitTests/ResidentSessionTests.swift` 五条不变量，`xcrun swift test` 1225 tests / 164 suites 全绿。
- 真机（iPhone 17, `00008150-001C225C3EBB401C`）端到端：`SessionHeaderUITests.testTheParentPageCatchesUpAfterAThreadOnALiveHost` —— 在本机已配对的宿主上打开名册第一行会话，点「新 thread」fork 并进入子页，返回父页后读 `transcript-row-count`，断言行数不小于离开前且不为零。2026-10-28 实测通过（16.864s）。
- 该用例用真机已持有的配对而不是 `-WhaleOrigin`：fixture 车道没有 socket，子页在屏期间不会有帧到达，因此证明不了「帧被丢掉」这件事。
