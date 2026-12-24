# Agent Note: 帧预算与历史分页的规模裁定，以及取代 §8.3 的旧结论

Status: implemented

## Problem

用户在真机上用完一轮之后，提出三个互相牵连的要求，而每一个都推翻了先前的某个决定：

1. **"每一条会话的大小限制在 256 KB 也太小了吧？你把这个上限改到 10 兆。"**
   帧上限原本是 [protocol-v1](../../../../docs/protocol-v1.md) §1 的 256 KiB，而 §8.3 明确写过"正确做法是把超大的整轮记录从基线投影里过滤掉，**而不是**放宽帧上限"。这条要求直接取代那条裁定。
2. **"大绘画（会话）也像小绘画一样秒开，那这个分页就是很有必要的，比如说每一页是 512 KB。"**
   上限放宽只解决"打不开"，不解决"打开慢"：所有字节仍然在一次开帧里到齐。
3. 期间还查出两处**与上限无关**的缺陷（子代理会话读不到历史、`URLSessionWebSocketTask` 的 1 MiB 默认值），它们各自有自己的记录，本记录只覆盖"规模"这一条线。

## Decision

- **帧上限 = 10 MiB（10485760 字节）**，host 与 client 各一个常量（`envelope.ts` 的 `MAX_FRAME_BYTES`、`ProtocolV1.maxFrameBytes`）；协议里四处派生判定与客户端的 `URLSessionWebSocketTask.maximumMessageSize` 全部跟着它走。§1 的数值已更新，§8 作为历史记录逐字保留（见 [protocol-v1](../../../../docs/protocol-v1.md) §9.6）。
- **分页单位 = 512 KiB（524288 字节），按 entry 切、不按 turn 切**：一轮的 entries 可以跨页（回合外壳带自己的 `seq`/`endSeq`/`reason`），单条 entry 超过整页预算时独占一页、**绝不拒绝**。`session.history` 是只读的往回读；`session.snapshot` 在客户端声明 `session.snapshot.page.v1` 后也只回最新一页。
- **两个能力都"公告即生效"**：`hello.cap` 里出现才改变行为，不出现（含所有既有客户端）逐字节维持旧行为，连请求里的 `maxBytes` 也一并忽略。
- **本轮的边界（用户 2026-10-16 选定 A）**：只交付"首屏 ≤512 KiB + 窗口内往回翻"；`session.history` 只能回溯到开帧窗口（宿主 `maxMessages: 200`）的最旧 entry，更旧内容需要的 `session/page`（已实测可用）留待下一轮。

## Alternatives considered

- **只放宽上限、不做分页**（用户最初的提法）。实测否决：放大上限只让"拒绝"变成"收下"，首屏仍是一次 3.4 MB 的帧；而且放宽上限本身不产生任何页。
- **只做 trim（不发客户端渲染不了的记录）、不做分页**。我一度以为 trim 能把超大基线瘦到上限以内，**实测否决**：真实会话上 trim 只省 18%（2,739,091 → 2,239,529 B），因为大头是它**要渲染**的 `tool/result` 与 `assistant/message`。trim 仍保留（它让每页装进更有用的内容），但它不是秒开的手段。
- **把 `session.snapshot` 的默认行为改成"只回一页"**。否决：装在用户手机上的旧客户端会因此只看到最新一小段、且没有往回翻的路径——那是回归。所以走能力门控。
- **让 `session.history` 顺带返回 `nextBefore`**。否决：下一页游标就是本页最旧 entry 的 `seq`，与 `before` 是同一个值；多一个字段等于给同一事实建第二个家。`session.snapshot` 只额外给一个 `hasMore`（客户端无法从单页判断还有没有更旧）。
- **自己解 `session.v4.jsonl.zstd` 去读历史**（在查子代理会话时考虑过）。否决：那等于让桥拥有一套属于宿主的压缩格式与磁盘布局，并给客户端第二份与实时流不一致的事实源。

## Consequences

- **首屏字节与耗时**（同一会话、集成后的宿主实测）：3,559,583 B → **521,036 B**（≈1/6.8）；打开到首屏可见 391–446 ms → **63–90 ms**。走完 7 页 / 312 条 entry / 0 重复 / 最大页 511.2 KiB。
- **窗口边缘就是回溯终点**：超出 `maxMessages: 200` 的更旧历史在手机上仍不可达，已写入协议 §9.5 的已知边界与 host 侧 README。
- **单条 entry 大于 10 MiB** 时承载它的那一页仍会超帧上限（规格要求"绝不拒绝"，故不夹取），同样是已知限制。
- 既有的 `snapshot-too-large` 在声明分页能力的连接上不再出现；未声明的连接保留它。
- 规格侧的取代关系写在 [protocol-v1](../../../../docs/protocol-v1.md) §9.6；子代理会话与传输上限那两条线各自的取舍见同目录的 `2026-10-16-ios-history-paging-and-unreadable-sessions.md` 与 `2026-10-16-ios-large-frame-projection-off-main.md`。
