# Agent Note: 手机要翻到会话开头，得有一条只读持久存储的方法

Status: implemented

## Problem

Turns 面板列出的轮次数长期对不上宿主。追到根上不是切轮算法，是**手机能取到多少行**：`session.history` 切的是 `session/follow` 开帧那批 `records`，而桥开窗固定 `maxMessages: 200`（`packages/dsh-remote-bridge/src/core/connection.ts`），所以它最深只能到窗口最旧那条 entry，与客户端声明什么能力无关地停在那里。

三种能力组合的实测（2026-10-18 真机，同一场会话）：

| 客户端在 hello 里声明 | `session.history` 能翻到 | 会话能否打开 |
|---|---|---|
| trim + page（当时现状） | 约 531 条 entry ≈ 5 轮 | 能 |
| 只声明 page | 约 600 条 entry | 能，但基线慢 |
| 两者都不声明 | 全部 1767 条 entry ≈ 8 轮 | **不能**：`session.snapshot` 超时 |

第三条否掉了"为了翻到底去掉能力"这条捷径。桥侧当时也没有深历史方法：`session.page` 对桥回 `unknown-method`。宿主的 `session/page`（`beforeSeq` 向后翻页）一直可用，只是桥没暴露。

## Decision

规格写在 [protocol-v1 §18](../../../../docs/protocol-v1.md)，这里只记取舍。

### 1. 新方法只从宿主 `session/page` 取数

`session.history.deep` 每次请求直接问宿主持久存储，**完全不碰 follow 订阅**。这样它的深度与开窗、与客户端声明的基线能力、与这条连接此前开过什么流全部解耦；同一个 `before` 必得同一页。

### 2. 每页两次宿主读，不做跨请求缓存

宿主的 `session/page` 要求 `throughSeq` 必填、且必须是日志里真实存在的 seq（`-1` 得到空页），所以"省略 before 即最新一页"没法一次调用拿到：先读 `session/projections` 的 `asOfSeq` 当 `throughSeq`，再按 `beforeSeq` 翻页。这个约束是读宿主类型与实现时发现的，不是设计选择。

**没有改用 follow 开帧取游标**：那会重新把这条方法与订阅/流生命周期绑在一起，而"与 follow 基线无关"正是它存在的理由。

宿主一页可能很大（默认"≥50 条 user/assistant 消息且跨 ≥2 个 turn/start，或 500 条消息"），桥在其上按 `maxBytes` 再切；因此同一个宿主窗口可能被连续几页重复取回。按正确性优先接受这个开销：缓存要引入按连接的状态与失效规则，而它的收益只在页数与宿主调用次数上，不在语义上。

### 2b. 深历史页不按 trim 裁剪

`session.history` 对声明了 `session.snapshot.trim.v1` 的连接走裁剪后的投影；深历史页直接返回持久存储的原样 entry。理由是同一个：能不能翻到底不该取决于客户端声明了什么。代价是同样的 512 KiB 预算下可渲染行更少（本仓实测会话：3773 条事件里 1122 条可渲染），以及客户端会按既有约定跳过不认识的事件类型。

### 3. 切页复用 `session.history` 的实现

`pageTurns(turns, before, maxBytes, measure)` 同一份贪心 + 真实编码字节复核。两条方法因此不可能对同一条 entry 的边界给出不同答案，"单条超预算独占一页、不整页拒绝"也自动成立。

### 4. 这条方法不做能力门控

与 `questions.v1` / `jobs.v1` / `agents.v1` 不同：不管客户端声明不声明，桥都服务 `session.history.deep`；`session.deep-history.v1` 只进 `hello.r.capabilities` 作为公告。理由是本节只新增方法与响应形状，不产生事件、不改既有方法；而客户端无论如何都要处理 `unknown-method`（旧桥就这么答），再叠一层握手协商不增加安全性，只增加分支。

### 5. 客户端先问新方法，`unknown-method` 就为这个会话退化

退化发生在既有的 `HistoryPager.fail(unsupported:)` 里：deep 失败只降到 `session.history`、保留同一 cursor 与 `hasMore`，并且每个会话只记一次（重建 pager 时直接以 legacy 起步，不再问）。UI 对这层退化静默——行照旧到达，只是换了一条方法；两种方法都没有时才出那句提示。

### 6. 区分「支持深历史」和「这场会话仍有消息」

`session.snapshot.hasMore` 只描述这次开窗的投影，`session.deep-history.v1` 只描述方法可用性。前者为假就停止会漏掉窗口外的消息；只看后者会让只有一条消息的会话也出现翻页操作。裁剪后的第一条可见消息可能从 `seq 8` 等非零值开始，因而也不按行数、首条消息序号大小或轮次猜测。

两端只在快照未确认还有消息、宿主支持深历史且有非零游标时，在首屏之外用只读深历史接口检查。先不显示入口，检查不改正文、锚点或用户翻页游标。内部记录不计作消息；仅有这些记录时沿有效游标继续，预算每页 64 KiB、最多 5 页。确认到头就保持隐藏，发现消息或达到上限而游标仍在推进时才开放手动翻页。暂时失败可重试，切会话、断开或更换分页器后不接收旧结果。

代价是这类不确定的首屏多一次或少数几次只读请求。检查结果不另缓存正文；用户真正翻页时从原始游标按正常页预算读取，不会因为检查而跳过第一条历史。

## Alternatives considered

- **混合取数**（窗口内游标读 follow 基线、更旧读 `session/page`）：宿主调用更少，但要在接缝处证明两个来源的 `seq` 同源，一旦不同源就是重复或空洞——这正是本次验收最难证的一条。放弃。
- **去掉两个基线能力换全量**：能让手机翻完 1767 条，但 `session.snapshot` 超时、会话根本开不出来。打不开比少列几轮严重得多。放弃。
- **放宽帧上限 / 直接放大 `maxMessages`**：只把墙推远一点，1719 条与 3773 条的会话仍然会撞墙，且每次都让开屏更贵。放弃。
- **客户端自己拼接两个来源**：把接缝搬到最难测的一侧（手机），且每次翻页都要判断"这一页来自哪一层"。放弃。

## Consequences

- 翻页成本从"零宿主调用"变成"每页一次宿主调用"。页数由会话规模决定，与窗口大小无关。
- 旧宿主（没有这条方法）退化到今天的边界，行为与本次变更前逐字节一致；手机照样能开、能翻，只是翻不到底。
- `session.snapshot` 与 `session.history` 一个字节没动，`session.snapshot.trim.v1` / `session.snapshot.page.v1` 继续声明。
- 轮次数仍是"手机真正读到的轮次"，只是现在读得到开头：宿主 `turn/start` 几次，面板就该显示几轮。
- 这条通道与 §17 的 Agent 通道合并进同一协议之后，`hello.r.minor` 停在 **7**（两条通道各自单独在位时都是 6），能力数组九项。

## Evidence

- 客户端：`xcrun swift test` 376 → **387 例 / 50 suite 全过**（新增 11 例，含 1122 条 entry 走 9 页翻到第一条、水位严格递减、无重复无空洞；退化路径 deep=1 + legacy=5 走完 300 条且只记一次）。
- 旧桥基线：`scripts/deep-history-probe.mjs` 对未更新的宿主回 `unknown-method` 并以退出码 2 结束；该宿主 `hello.r.capabilities` 里没有 `session.deep-history.v1`。同一条 UI 用例当时在真机上只读到 5 turns。
- 热加载后的真实走读：20 页、3773 条 entry、每个 seq 恰好一次、页内升序与跨页回退全过、末页 `hasMore=false` 停在 `seq 0`、最大帧 524128 B；`data.turn` 覆盖 1..9。
- 快照回归：`session.snapshot` 对 11 场会话逐一返回正常（最大 6.49 MB），无 `snapshot-too-large`。
- 真机：iPhone 17 上同一条 UI 用例 `TEST SUCCEEDED`（62.8 s），标题 9 turns；模拟器（Wordbook Demo）同结果。
- 宿主侧计数（目标会话 durable 记录，3773 条事件）：`turn/start` 9 次、`data.turn` 取值 1..9 共 9 个、可渲染 entry 1122 条。
