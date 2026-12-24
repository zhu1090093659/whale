# Agent Note: 工具结果不是"你"，行标签按 harness 的 source.kind 归属

Status: implemented

## Problem

真机上，`read_image` 这类工具调用的结果被画成了**用户消息**：行标签是 "You"（蓝色人形胶囊），下面挂着 `fix-card.png`、`fix-turns.png` 的图片卡。用户贴出的截图是直接证据。

根因：[SessionDetailView](../../../../ios/App/SessionDetailView.swift) 的 `roleTag` 用行的 kind 决定归属——`kind == .user` 就写 "You"。而 harness 把大量自身投递写在同一个 `user` 角色上。本会话实测，带 `<path>` 图片标记的 `user/message` 有 54 条，source.kind 全是 `ptc-mode`（prompt-tool 模式下工具结果回流的那条通道），另有 1 条 `subagent-settled`。

也就是说：kind 不是作者。这一点在上一轮的轮次问题里已经踩过一次（按 `user` 行切轮次），那次只修了计数，没修显示。

## Decision

### 1. 行上带 source.kind，作者由它推导

`TranscriptItem` 增加 `sourceKind: String?`（`user/message` 取 `source.kind`，工具行记 "tool"），并给出 `author`：

| source.kind | author | 标签 |
|---|---|---|
| user / user-approval | person | You |
| ptc-mode / tool / tool-result / tool-jobs | tool | Tool |
| model / agent-message / subagent-settled | agent | Agent |
| 其余（runtime-context、llm-verifier、skill-* …） | host | Host |

没有 source 的行（旧缓存）按 kind 兜底，并且**永不**把 harness 行升级成人：`user` + 没有 `fromPerson` → host。

### 2. 标签跟着 author，颜色也跟着

".person" 仍是蓝底人形胶囊；tool / agent / host 用中性 `supporting` + `surface2`，与 kind 无关。这样"谁在说话"与"哪一类行"解耦，harness 以后再加一种 source，落到 host 而不是冒充人。

### 3. 缓存升到 v3

v2 的行没有 sourceKind，会全部读成"未知"→ 全部按 host 兜底，正好把工具行标成人。换文件名（`transcripts-v3.sqlite`）重新投影，比写迁移诚实。

## Alternatives considered

- **只把 `ptc-mode` 特判成 Tool**：harness 每加一种投递方式就漏一次；按 source.kind 落到四类作者，漏的那一类会归到 host，不会冒充人。
- **把非人 `user/message` 改成 `.notice` kind**：会丢图片卡与正文排版（notice 走另一套渲染），改动面比换标签大。
- **靠 `fromPerson` 一个布尔判断**：只能说"是不是人"，说不出"那是谁"；标签只能写成"Not you"，没有信息量。

## Consequences

- 工具结果行现在写 "Tool"、用中性色；"You" 只属于真正的人话。轮次计数与行归属从此同一个来源（source.kind / turn），不再各用一套启发式。
- 旧缓存必须靠 v3 作废：否则一段时间里工具行会被标成 Host（不是 You，但也不准）。
- `author` 是纯函数，覆盖 6 例单测（prompt / ptc-mode 工具结果 / agent 转述 / host 上下文 / 无 source 兜底 / 标签与字形）。

## Evidence

- 数据：本会话 `user/message` 176 条；其中带图片标记的 54 条 source.kind 全为 `ptc-mode`。
- 单测：[TranscriptAuthorTests](../../../../ios/Tests/RemoteKitTests/TranscriptAuthorTests.swift) 6 例；`swift test` 368 例全过。
- 真机：新包已装（`3e488cd` 之后的工作树构建）。截图里那一屏正好是会话尾部，没有工具结果行；旧缓存作废后第一次加载已重新投影，向上滚到 `read_image` 那几行即可看到标签从 "You" 变成 "Tool"。
