# Agent Note: 一轮由 harness 的 turn 编号决定，不是由某类行决定

Status: implemented

## Problem

手机上的轮次数与 DSH 本体对不上：同一会话 DSH 显示 5 轮，手机上接近十几轮；Turns 面板里前几行的标签是 `{"code": …`、`<path>/tmp/…</path>` 这类工具负载。

这里连着踩了两个坑，第二个是把第一个修坏之后才发现的：

1. **按 `user` 行切**（[TurnAnchors.swift](../../../../ios/Sources/RemoteKit/TurnAnchors.swift) 原实现）：harness 把大量自身投递写进同一个 `user` 角色——系统提醒、agent 转述、subagent 结算、verifier 裁决、工作上下文、prompt-mode 标记。本仓这个会话实测 176 条 `user/message`，其中真人只有 35 条。
2. **改成只按"人写的消息"切**：规则对了，数字更糟——手机只拿到最近一窗，一窗里通常只有一条 prompt，于是 Turns 面板从十几行掉到 **1 行**。真机实测就是这个结果。

真正的事实是：**harness 自己就在每条 entry 上写了轮次号**。`assistant/message`、`tool/call`、`tool/result` 都带 `data.turn`，而 `user/message` 不带（prompt 在该轮开始之前投递）。本会话最近 200 条 entry 的 `data.turn` 分布是 `52…57` 六个值——这正是 DSH 那个 "5 轮" 的量级，也说明"一窗六轮"才是手机该显示的东西。

## Decision

### 1. 行上存 harness 的 turn 号

`TranscriptItem.turn: Int?`，由 `data.turn` 直接填。旧缓存没有这个字段，读作 nil（见第 3 条）。

### 2. 轮的边界按编号变化来切

`TurnAnchors.anchors(of:)` 先给每行定一个 turn key，再在 key 变化处落一个锚点。
key 的规则（`turnKeys(of:)`）：

- 行自带编号 → 用它。
- 不带编号（`user/message`）→ **向后看**，取它之后第一条带编号的行的轮次。prompt 因此落在它开启的那一轮的开头，这正是 Turns 面板想要的标签来源。
- 仍然没有（窗口尾巴上一条还没回复的 prompt、或整段都没编号）→ 接在上一轮之后单独成一轮，而不是并进上一轮。

首行落在轮中间时（窗口从一轮的中段开始），锚点就在首行，标签优先取该轮里第一条人写的文本，其次才是任意第一条文本——这是"标签是工具负载"这个报告的直接修法。

### 3. 缓存换文件，而不是就地迁移

`TranscriptCache` 的库文件改名为 `transcripts-v2.sqlite`。v1 里存的行没有 turn 号，全部 nil 会读成"一轮"，正是这次要修的形态；投影本来就从 host 重建，旧文件留着不用即可，不值得为它写迁移。

## 补记：列表会沿 history 走回第一轮

第一版按窗口显示，真机上出现"Turns 只有三行、实际有八轮"。协议里没有轮次数这种东西，唯一办法是把历史翻完。所以打开 Turns 面板时会调 `SessionStore.loadEntireHistory()`：循环 `loadOlderHistory()` 直到 `pager.hasMore` 为假，两个兜底条件是页数上限 400，以及"这一页没让行数变化"就停。

- 代价只在打开面板时发生，不是每次开会话：本会话 4 MB 记录、十几页，真机上一次走完并列出了全部轮次。
- 走的过程中面板底部有一行 "Reading older turns…"；走完若仍有剩余（撞页数上限）会说 "Older turns are still on the host."。
- 走完后锚点因为"首行变了"自然重建，轨道与按钮的 `count > 2` 判定也随之稳定。

## 补记二：为什么手机只到 5 轮（能力开关与历史边界）

真机上这场的 Turns 是 **5 turns**，而宿主的记录是 8 轮。追到根上不是算法，是**手机能取到多少行**：

| 客户端在 hello 里声明 | session.history 能翻到 | 会话能否打开 |
|---|---|---|
| trim + page（现状） | 约 531 条 entry ≈ **5 轮** | 能 |
| 只声明 page（去掉 trim） | 约 600 条 entry | 能，但基线慢（20 s） |
| 两者都不声明 | 全部 1767 条 entry ≈ **8 轮** | **不能**：`session.snapshot timed out` |

第三条是实测：去掉两个能力后基线不再分页也不再裁剪，这场会话直接开不出来。所以"为了 8 轮去掉能力"的路线被否掉——**打不开比少列几轮严重得多**。

桥侧也没有深历史方法：`session.page` 对当前桥回 `unknown-method`（探针实测），协议文档里"已实测可用"指的是宿主进程内的 API，不是这条 WebSocket 链路。因此要让手机列全 8 轮，必须由桥新增一个深历史方法；在那之前，Turns 面板显示的是**手机真正读到的那几轮**，标题里的数字就是它的口径。

## Alternatives considered

- **按 `turn/start` 计数**：最贴近 DSH 的计数器，但裁剪后的基线只发 `user/message`、`assistant/message`、`tool/call`、`tool/result` 四类 entry，回合外壳不进手机。
- **仍按"人写的消息"切**：规则正确，数字塌成一（本轮真机实测）。窗口里只有一条 prompt、却有六轮，所以按 prompt 数永远对不上。
- **就地迁移 v1 缓存**：要读一遍没有信息量的旧行再补编号——补不出来。换文件名更诚实。

## Consequences

- 轮次数现在等于"窗口里出现的 turn 号个数"，与 DSH 同口径；窗口外的轮次仍然数不到，这是数据边界（要补就得沿 `session.history` 往回翻，另一次变更）。
- 轮次编号是**本文档内的序号**（0 起），不是 harness 的绝对 turn 号：窗口从第 52 轮开始时，列表第一条仍是 "1"。
- 标签优先人话，其次任意文本：一段没人话的轮次（全工具）仍会有标签，而不是空白。
- `TranscriptItem` 多了两个可选字段（`fromPerson`、`turn`），旧缓存靠改名整体作废。

## Evidence

- 数据：本会话 1739 条可渲染 entry，`data.turn` 覆盖 assistant/tool 全部三类（563+500+500），`user/message` 176 条全部没有；最近 200 条 entry 的 turn 号是 `[52, 53, 54, 55, 56, 57]`。
- 单测：`TurnAnchorsTests` 十例，含"窗口从轮中间开始仍显示该轮"、"没回复的 prompt 自成一轮"、"harness 写的 user 行不开新轮"。
- 真机：卡片浮在 transcript 底缘、输入条不受影响（渲染（`docs/evidence/2026-10-18/ui-2026-10-18-question-card-floating.png`） 为同结构的模拟器版本）。
- 边界：滚动与点按手势没有由命令行驱动过；轮次面板的真机截图没有入库（画面里是用户本人的会话内容）。
