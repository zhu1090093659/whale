# Agent Note: 首开用磁盘上的游标，且「应答落在游标之前」一律按 reset 处理

Status: implemented

## Problem

「每次打开会话都慢」是三个缺陷叠在同一条链上，任何一个单独留着，这条链都还是坏的。

**一、请求侧只有内存里的游标。** `SnapshotCursor.decide` 的 `heldSeq` 只来自 `heldBaseline`，而 `SessionStore.open` 在画缓存之前把它清零、`closeSession` 再清零一次，进程退出更是全丢——于是每一次打开都是整份基线（`maxBytes` 1.5 MiB）。磁盘上的 `CachedTranscript.lastSeq` 明明在，却只用来画缓存与写回水位（`persistCache`），从不进请求。这条与 [重连时的增量快照](../architecture/2026-10-19-incremental-snapshot-on-reconnect.md) 是同一个能力的两半：那条只让「重连」省字节，因为游标活不过一次 open，而首开恰好是最贵的那次。

**二、那份磁盘水位不一定持久。** `session.delta` 的 `seq` 是**按连接**从 1 起的计数器（[protocol-v1](../../../../docs/protocol-v1.md) §5，`SeqTracker` 逐字写着同一件事），而回合结束那一支把它 `max` 进了 `lastAlignedSeq` 再落盘，于是盘上可能躺着一个连接内序号。首开若拿它当 `sinceSeq`，问的不是宿主所在的任何位置。

**三、宿主没有反向保护。** 它的连续性证明只拿「自己还服务的最旧 entry」与 `sinceSeq + 1` 比，从不拿**它自己回的位置**与请求的游标比；客户端游标比宿主的新时，连续性是「成立」的，应答是**空增量 + `mode:"since"` + `reset:false`**（宿主 `connection.ts#sinceAnswer`，形状由 `tests/snapshot-since.spec.ts` 逐字段锁死）。客户端的空增量那一支把这个读成「没有新东西」，还把应答的 `lastSeq`（比游标低）写成了下一次的 `sinceSeq`；等它下一次高于宿主，游标与它自己的标记行之间那段就永久跳过，而 `SnapshotMerge.merged` 不做 id/seq 去重（只按 task 的 `seq` 覆盖判重），所以反过来也补不回来。

## Decision

四件事，一起改才成立：

1. **游标有持久来源**：`CachedTranscript` 增加 `marker`——该水位结束在**哪一行**。只有数字是不够的：增量要接在标记行后面，冷启动没有行就没地方放。缓存文件名 v5（`marker TEXT` 列），按本仓既有约定「一行学到一个字段就换一次文件名、旧文件不迁移」（v2 回合号、v3 source kind、v4 后台任务通知同理）。`paintCachedTranscript` 画完行就把 `HeldBaseline(seq:marker:)` 一并种回去，于是磁盘成为游标的唯一来源。
2. **两处清零改判据**：`open` 与 `closeSession` 不再丢游标，位置是否可用改由 `continuableBaseline` 判——**标记行必须在屏上**。这条比「某个边缘记得清一下」强：它说的是增量能不能落地，而清不清只是它的一个近似。落地不了时整份问，代价一个窗口；带着落地不了的游标问，代价是整页（应答被 `markerLost` 丢掉，页面上什么都不剩）。
3. **水位只写持久值**：回合结束不再把连接的 `seq` `max` 进 `lastAlignedSeq`，盘上的水位因此恒为宿主的 `lastSeq`。行增长仍会触发写盘（`persistCache` 的去重按行数也按水位）。
4. **护栏**：`SessionHistory.incrementCannotContinue(sinceSeq:inSnapshot:)` —— 任何 `mode:"since"` 且**应答位置低于游标**（或读不出位置）的应答都不能续；`loadSnapshot` 把它读成宿主没发的 reset：丢弃缓存行（`paintedPrefix = []`、`heldBaseline = nil`），再问一次整份。两次请求，第二次就是不声明能力时本来就会发的那一个。等号不算落后——宿主站在游标上、没有更新的 entry，正是那个不增行的正常增量。

## Alternatives considered

- **只把磁盘水位读出来当游标、不加护栏**。落选：宿主对「比它自己的新」的请求恰好也回 `since`，游标被拉低之后下一次就跳段；护栏是这条链上唯一能兜住它的东西。
- **把 `marker` 塞进已有的 items blob，或对旧库做迁移**。落选：本仓对这份投影的约定是「加字段就换文件名、旧文件留给系统回收」（见 `TranscriptCache.defaultURL` 的注释），迁移会给一个可随时重建的投影写永久代码。
- **在空增量那一支取 `max(lastAlignedSeq, rendered.lastSeq)`**。落选：那只是把错误推迟一次；而且 `heldBaseline.seq` 是标记行的位置，取 max 会让它声称一个它并不覆盖的位置——[落后的空基线不再抹掉行](../bug-fix/2026-10-28-stale-empty-baseline-keeps-local-rows.md) 已经写下「行站在哪里，水位就得说哪里」。护栏放在读应答那一侧，一处兜住三支写点。
- **给 `SnapshotCursor` 加一个 `markerNotOnScreen` 拒绝理由**。落选：`decide` 是纯函数、入参只有 `Int?`，把「行在不在屏上」塞进去等于把整页状态搬进判断；位置可用与否留在 store，`decide` 继续只回答「这一次为什么整份」。日志那一行改在 store 里补，形状与既有那行同构。
- **让 `CachedPrefix.landing` 那条「答案比磁盘旧就保行」的规则接住 since 支**。落选：它只处理**空**基线；而 since 支的行必须接在标记行之后，保行会把同一行画两次。两条规则各管一种答案，不互换。
- **首开把游标留着但缓存未命中时也发**。落选：那就回到第三点的失败模式——标记行不在屏上，应答无处可落，整页空着。

## Consequences

- 单测：`Remote/Tests/RemoteKitTests/SnapshotSinceTests.swift` 新增 `@Suite("Cursor from the disk")` 五条（首开带磁盘游标、应答落后按 reset、关视图后再开仍带游标、未声明能力的宿主一律不带、纯函数真值表），`TranscriptCacheTests` 新增一条 `marker` 往返。全量 `xcrun swift test`：**1802 用例 / 231 套件通过**（改动前 1796 / 230）。
- 行为变化：宿主的应答位置读出不来时也按 reset 处理（旧逻辑会把它当 `sinceSeq: 0` 续下去）。
- 未证明：真机没有测时读数，本轮的证据是请求形状与行数，不是字节数与耗时；首开的实际收益要一次 `make measure-device` 才算验收。
- 已证否（本轮更正）：上一版这里写「增量被 `maxBytes` 截断时宿主的 `lastSeq` 语义未查清」。查过宿主源码后不成立——**增量不按字节分页**：`#sinceAnswer` 的增量分支不施加任何 page budget（`connection.ts:1512-1529` 没有 `pageBudgetOf`），唯一的回退是 `Buffer.byteLength(...) > MAX_FRAME_BYTES`（`connection.ts:1597`）即 10 MiB 帧上限，而那一条回的是**整份基线**，不是截断的增量。应答里的 `lastSeq` 取 `opening.baseline.cursor`（`connection.ts:1507/1596`），即会话最新位置，`turns = turnsAbove(projection, sinceSeq)`（`dsh-frames.ts:800-808` 只留 `entry.seq > watermark`）覆盖水位之上的全部 entry，所以「应答位置高于最后一条送达 entry」这种形状不存在。段与段之间的缺口由连续性判据挡：窗口最旧 entry > `sinceSeq + 1` 即回整份基线（`connection.ts:1595`），窗口内不会漏段。本记录因此不再把这条列为风险。
- 仍未闭合：「宿主回空基线、本机水位更高」那一支保留下来之后，`heldBaseline.seq` 表示的是本机水位而非宿主的；首开从磁盘读它时同样只靠护栏兜底（落后即整份，不跳段）。上一轮记录把这一点列为未证明，本轮没有改变它。
