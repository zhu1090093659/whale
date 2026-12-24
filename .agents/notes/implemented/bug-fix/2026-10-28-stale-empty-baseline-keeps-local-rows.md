# Agent Note: 落后的空基线不再抹掉手机上已经收到的行

Status: implemented

## Problem

Duo 模拟器 + 本机宿主，2026-10-28 的同一段日志：

```
08:21:19 SYNC snapshot(open) -> 0 rows, lastSeq=3, 0 turns         新建会话首次进入，确实空
08:21:45 RECV ev seq=467 turn-end completed                        这一轮跑完，页面 7 行，turn-end 已落缓存
08:22:04 RECV res id=38 {"turns":[],"lastSeq":3,"hasMore":false}   返回再打开，宿主回了落后的空窗口
08:22:04 SYNC snapshot(open) -> 0 rows, lastSeq=3, 0 turns         页面变成 No history in this session yet
```

进入会话时 `paintCachedTranscript` 先把缓存行画进 transcript，并把缓存水位写进 `lastAlignedSeq`（7 行、seq=467）。随后基线落地那一支用 `CachedPrefix.older(than:cached:) + rendered.items` 组结果，而 `older` 的既有契约是「基线没有 durable seq 就什么都不锚定」——空基线返回 `[]`，于是 `[] + []` 把已经收下并落盘的 7 行换掉。行没了，剩下的只有 `TranscriptRender` 的 `nothingYet`，那句话是「这个会话还没有历史」，而它刚刚跑完一轮。

缺陷不在「缓存被判无效」，而在**一条空基线被当成了有权威的窗口**：它没有行，因此没有任何位置可以压过手机上已有的水位。

## Decision

规则进 `CachedPrefix.landing(baseline:baselineSeq:cached:localSeq:)`，纯函数、无 I/O，返回 `Landing`（`rows` / `prefix` / `seq` / `keptOverEmptyBaseline`）。真值表四条：

| 基线行 | 本机行 | 本机水位 vs 基线 lastSeq | 结果 |
|---|---|---|---|
| 有 | 任意 | 任意 | `older + baseline`，`seq` = 基线的（与改动前逐字相同） |
| 无 | 无 | 任意 | 空 |
| 无 | 有 | 不高于 | 空（宿主的当下说法优先，等号也算不高于） |
| 无 | 有 | 严格高于 | 保留本机行，`seq` = 本机水位 |

**为什么不是「任何空基线都保留」**：空基线是本机手里唯一没有位置可比的答案，而「本机水位更高」正是它落后的证据；把这条判据去掉，等于让手机永远不接受宿主说「这个会话空了」。反过来，基线带行时它有位置，窗口内的行是宿主此刻的答案，窗口外的行仍归 `older` 管——两条规则各自只处理自己那一种答案。

**`seq` 跟着行一起留在本机水位**（不是基线那一个）：这是同一处缺陷的下一次发作路径。缓存按 `lastAlignedSeq` 落盘，若把 3 写回去，下一次进入本机水位就是 3，而宿主仍说 3——「严格高于」不再成立，同样的行再丢一次。`heldBaseline` 的 seq 与 marker 同改，理由相同：行站在哪里，水位就得说哪里。

保留时落一行 `CACHE`，与既有的 `CACHE painted N rows seq=K` 同形：

```
CACHE kept 7 rows over empty baseline seq=3: local seq=467
```

`SessionStore` 只动基线落地那一支（`CachedPrefix.landing` 的调用、水位两行、pager 起始游标改读 `landing.prefix`，语义与改动前的 `carried` 逐字相同）。没有新增重试、延时、轮询，也没有对宿主为何落后的任何猜测。

## Alternatives considered

- **任何空基线都保留本机行**。落选：那让「宿主说这个会话空了」永远画不出来，缺陷从一个方向翻到另一个方向。
- **判据写成「本机有缓存行就保留」**（不比较水位）。落选：缓存行数与宿主的位置无因果关系，一个刚被别处写空的会话会被手机用旧盘内容顶住。
- **在视图里判 `transcript.isEmpty && !paintedPrefix.isEmpty`**。落选：SwiftUI body 无法断言，四条真值表只能靠人眼；抽成纯函数之后它们是 4 条 `@Test`。
- **保留行但水位仍写基线的 lastSeq**。落选：见上，第二次进入会把同样的行再丢一次，等于把缺陷留在下一轮。
- **给 `CachedPrefix.older` 加一个「空基线返回缓存」的旁路**。落选：`older` 的契约（没有位置就不锚定）是 pager 与旧用例共同依赖的，改它会同时改掉「基线带行」那条路径的输入；新规则是第二条规则，不是第一条的例外。
- **判据放宽到「不高于」也算落后**（即 `localSeq >= baselineSeq`）。落选：`lastAlignedSeq` 在缓存画入时就是缓存自己的水位，若基线回的是同一位置的空窗口，本机并没有「更靠前」，那正是宿主在陈述这个会话为空。等号留给宿主。

## Consequences

- 单测：`Remote/Tests/RemoteKitTests/StaleEmptyBaselineTests.swift`，四条真值表各一条 `@Test`；「基线带行」那条同时断言 `rows` 与 `prefix`，把「与改动前逐字相同」钉成可执行断言。先红后绿：HEAD 上第一条为红（`landing.rows.map(\.text) → []`），实现后 `xcrun swift test` 全绿。
- 没有 store 级端到端用例：真值表测的是规则，`SessionStore` 里「`paintedPrefix` + `lastAlignedSeq` 在基线到达时确实是缓存那一份」这条通道仍只有代码与日志可读，缺的是一条把 `session.snapshot` 空答案喂进 store 的用例。
- 未证明：`snapshotSince` 增量通道在保留之后的行为（`heldBaseline.seq` 现在是本机水位，下一次重连会从那儿问增量）。这条没被任何用例覆盖，留给真机日志。
- 旧记录的关系：`CachedPrefix.older` 那条「更老的前缀」规则本身没有 owning 记录（在 `implemented/` 与 `proposed/` 里搜 `CachedPrefix`/`paintedPrefix`/`older(than` 均无命中，无法重建它由哪次变更引入），本次不改它的语义。相邻的两条记录是 [手机侧的逐工具卡片、Markdown 正文与 SQLite 缓存](../feature/2026-10-17-ios-tool-cards-and-transcript-cache.md)（缓存本身）与 [重连时的增量快照](../architecture/2026-10-19-incremental-snapshot-on-reconnect.md)（水位与 `heldBaseline` 的用法），本记录不动它们的决策。
