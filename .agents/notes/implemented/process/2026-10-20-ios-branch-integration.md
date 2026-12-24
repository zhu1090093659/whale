# Agent Note: 三条手机侧分支按序合进集成分支

Status: implemented

## Problem

三条手机侧分支各自从 `307765a` 切出、各自通过验收，而 main 已经前进到 `a77ab17`，带上了另一条会话线的成果：连接复用与拨号成本、重连增量快照（`session.snapshot.since.v1`）、问题卡的跳题与收起。两边动到了同一批文件——`Automation`、`SessionDetailView`、`ToolCardView`、`BridgeClient`、`ProtocolV1`、`SessionStore`、`Transcript`、`SessionHistory`、七个测试文件与 [protocol-v1.md](../../../../docs/protocol-v1.md)。

这里最容易犯的错是把冲突读成「选一边」。四条线的功能互相不重叠，任何一边被丢掉，手机就少一件事：删不掉成员卡、看不到话题线程、线程头没有锚，或者重连时把整份会话重画一遍。所以这次变更的判据只有一个：**合并后两套行为都在，且全量回归绿**。

## Decision

### 合并顺序与提交

按 `feat/agent-delete-ux` → `feat/topic-threads` → `feat/thread-anchors` 三次 `--no-ff` 合并，每次都停在提交前解完冲突再提交：

| 合并 | 冲突文件 | 处理 |
|---|---|---|
| `feat/agent-delete-ux`（`9df3fba`） | 无 | 该分支只动 `BoardRules`/`MemberDetailView`/`AgentThreadView` 与自带测试、记录，main 侧未触及同文件，自动合并即结果 |
| `feat/topic-threads`（`e7ae746`+`3b8d784`） | `Automation.swift`、`ProtocolV1.swift`、`SessionStore.swift`、`Transcript.swift`、`AgentChannelTests`、`DeepHistoryTests`、`EnvelopeTests`、`FrameDeflateTests`、`PendingCardRetentionTests`、`QuestionsTests`（10 处） | 逐处「两边都在」，见下 |
| `feat/thread-anchors`（`c538661`） | `SessionStore.swift`、`docs/protocol-v1.md`（2 处） | 注释按 §22 的现实改写、文档清单两节并列，另在合并处收口两处语义冲突 |

机械类冲突（能力数组字面量、自动化入口守卫、存储属性并列、文档清单两条）没有取舍空间，两边并列即可。真正的语义冲突有四处，都是「同一段代码被两条线各自解释过」：

### 一、`Transcript` 的 `tool/result`：折叠分支与 seq 回写不是二选一

main 在 `tool/result` 的 `else if` 上加了 `carriedCalls` 折叠分支（结果挂在上一页已有的一行上，只回填、不新起一行）；话题线程分支在同一处给命中 `callRows` 的行补了 `items[index].seq = entry["seq"]`，让合并行穿上结果自己的 `seq`，这样 `atSeq` 点到哪一半都能锚在它下面。

这两件事作用在不同的分支体上，冲突只是它们挨着了：**`seq` 回写属于 `callRows` 命中分支的尾部，折叠分支原样保留在它之后**。合并后的顺序是「命中本地调用 → 回填并改 seq」「命中上一页已折叠的行 → 交给 `foldedResults`」「都不是 → 自建一行」。

### 二、全量基线是「行替换、线程合并」，§22 取代 §13.6 那句

§13.6 曾写「快照裁剪的 entry 白名单不加入 `subagent/catalog`」，main 的注释据此说「基线不带 catalog，所以线程列表必须合并而不是整体替换」。`feat/thread-anchors` 的 §22 把这句话取代了：trim 基线**现在带** `subagent/catalog`，而且带 `callId`。

裁决：**行仍然整体替换，线程仍然合并**。替换行是基线本来就有的语义（它是行的权威）；合并线程是 §22.4 的硬要求——同一次重连里，基线既可能带来一个新锚点，也可能什么锚点都不带，而已经加载的子会话行、已有回复与展开状态都属于这一侧、不属于基线。把注释改成 §22 的说法，代码里的 `threads.merge` 一个字没动，因为它在两种说法下都正确，只是理由换了。

### 三、since 增量里的 catalog 条目：空分支也必须合并线程

这是唯一一处合并后**必须改代码**、而不是改注释的地方。main 的 since 路径有一个早退：

```
if rendered.items.isEmpty && rendered.foldedResults.isEmpty { /* 只有游标前进 */ return }
```

它成立的前提是「增量里没有行 ⇒ 没有新东西」。§22 打破了这个前提：`subagent/catalog` 条目不是行，它是线程头。一个只有 catalog 条目的增量，恰恰是「锚点自愈」唯一可能的到达方式——§22.3 记过那条不对称：实时的 catalog 往往先于点名它的 `tool/result` 到达，那一刻 delta 没有 `callId`，锚要等下一次基线补上，而「下一次基线」在这条连接上就是增量。

于是早退分支里补上 `threadLoader.cancelAll()` 与 `threads.merge(rendered.threads.threads)`，与两条非早退路径对齐，并补测试 `SnapshotSinceTests.incrementCarriesACatalogAnchor`：先开一份带 `tool/call` 的基线、没有 catalog；再让宿主追加一条带 `data.callId` 的 catalog 条目并重连；断言请求真的带着水位（`sinceSeq` = 基线的 `lastSeq`）、线程头出现且锚在那张卡下、以及增量没有把原有行重画一遍。这条测试在没有那个修复时是红的——它是这条合并的可执行证据，不是装饰。

### 四、`subagent/catalog` 的 `callId` 在哪一层：`data` 为准，entry 顶层留退路

main（以及它之前的基线）读 `(entry["callId"] ?? data["callId"])`，`feat/thread-anchors` 改成只读 `data["callId"]`——§22.1 把位置钉在 `data`，与 `label`/`mode`/`childCreatedAt` 同级，因为 `data` 是宿主原记录本体。

裁决：**`data` 优先，entry 顶层作为退路保留**（`(data["callId"] ?? entry["callId"])`）。§22 只改「桥把派生键放在哪」，没有说「放在 entry 顶层的读法要拒收」；删掉它换不来任何约束，只会让某个仍那样发的宿主静默丢掉锚点。实时 delta 的顶层 `callId`（§13.3）走的是另一条路（`SubagentSpawn`），两条路各自留在自己的层上，谁也没有被合并吞掉。

### 能力数组为什么只追加、不重排

`hello.cap` 是**冻结的顺序表**：宿主按位读它，测试逐字节断言它。因此 §15/§17/§18/§19/§20/§21 累积下来的规矩是同一条——**新名字追加在末尾，旧名字一位都不许挪**。

main 的 `session.snapshot.since.v1` 已经在末位，`session.fork.v1` 只能排在它之后，于是合并后是十四项、顺序为 `… frame.deflate.v1, session.snapshot.since.v1, session.fork.v1`。反过来把 fork 插到 since 前面会「更整齐」，但那就是把两个旧名字的相对位置改了：按位读这份表的宿主会看到一张它没被构建过的表。`hello` 的 `minor` 取两边的并集而不是各自的值，最终是 main 的 `1`（fork 只加一个名字，不单独提案 minor 升级，§21.1 讲的是 `hello.r.minor`，宿主侧的那个数）。

### 测试判据的改动（用例一条没删）

三个分支自带的新用例全部保留，只改了两条**判据**，因为它们断言的是「谁是最后一项」，而合并后这个问题的答案变了：

- `TopicThreadTests`：`dropLast().last` 从 `frameDeflateCapability` 改成 `snapshotSinceCapability`（§20 的名字现在排在 fork 之前），线上尾巴的断言相应变成 `"session.snapshot.since.v1","session.fork.v1"]`。标题里「fork 是最后一项」仍然成立。
- `SnapshotSinceTests`：整表断言补上 `session.fork.v1`，`hasSuffix` 允许 §21 的名字排在它后面；标题从「since 是最后一项」改成「since 在自己的追加位上，§21 的 fork 在它后面」。
- 另外六个测试文件里的能力数组与 `dropLast(n)` 序号按合并后的真值（14 项）重算，这是同一件事的算术后果，不是判据放宽。

## Alternatives considered

**逐条 cherry-pick，而不是 merge。** 三条分支各自带着自己的测试与记录，pick 会把「哪几次提交属于同一次验收」这件事拆散，也让「这条线的行为是否还在」失去唯一的对照点（`git merge-base` 与两侧树）。合并提交本身是证据。

**把 `forkCapability` 插到 `snapshotSinceCapability` 前面。** 语义上等价，线上不再等价：`hello.cap` 的契约是顺序表，重排等于让按位读它的宿主看到一张陌生的表。§21 的追加规则就是为这件事写的。

**把 since 增量也走整份替换路径（先拼前缀再整树渲染）。** 那会把 main 这次变更的全部收益扔掉——增量存在的理由就是不重画。反过来把「带 catalog 的增量」也并进早退分支的「没有新东西」判断，就是这次修掉的那个缺陷。

**只读 `data["callId"]`，按 §22 收紧。** 干净，但把 main 已有的一种读法当成错误处理掉了；§22 没有要求拒收，退路留着的成本是一行表达式。

**在文档里给 §21/§22 重排号。** main 今天没有这两节（顶部仍是 §20），所以两个编号原样保留、正文一字未改；`docs/protocol-v1.md` 的 §1–§20 在这次合并里没有任何一行变化，唯一的新增是顶部清单多了 §22 那一条。

## Consequences

- 能力数组从十三项变成十四项，顺序是 main 的十三项 + `session.fork.v1`；任何按 `dropLast(n)` 断言位次的测试都要按十四重算，这次已经重算并写明理由。
- 早退分支现在也合并线程：一次「没有新行」的 since 应答可能带来一个锚点。代价是那条路径不再只动游标，但收益是 §22.3 承诺的「重开会话就恢复」在这条连接上也成立。
- `subagent/catalog` 的 `callId` 两个位置都读，规范位置是 `data`（§22.1）；entry 顶层的读法没有测试守着，若某天确认没有宿主那样发，可以删掉。
- 未验证的东西写在交付报告里：没有连真桥做端到端（本机没有服务 `session.fork` 的桥），截图全部来自 fixture；`make structure` 与 `swift test` 的计数是合并后的真值，不是三条基线之和。
