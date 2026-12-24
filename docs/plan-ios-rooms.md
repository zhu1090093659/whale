# iOS 遥控器 · 房间与线程（v2，已交付）

状态：**已交付（M0a + M0b）**。本文件是「Slack 能借鉴什么」的设计载体；取舍理由与放弃的备选在 [Agent Note: 借鉴 Slack 的 UX，不借鉴它的协议](../.agents/notes/implemented/architecture/2026-10-18-slack-ux-not-rooms-protocol.md)，实现细节在 [手机上的子代理线程](../.agents/notes/implemented/feature/2026-10-18-ios-subagent-threads.md)，交付证据见 §11。

## 1. 结论（v2 修订）

**借鉴 Slack 的 UX，不新造一套房间协议。**

v1 草案曾提议新增 `rooms.v1` 能力。核实之后这条降级了：DSH 的 durable 事件**已经带来源事实**（`data.source.kind` + `role` + 可选 `rpcId`），会话的父子关系**已经是名册里的一等字段**。所以缺的是呈现，不是协议。协议只在撞上硬缺口时才加，且只加那一处。

| Slack 的那一面 | 值不值得抄 | 我们落在哪 |
|---|---|---|
| 线程（thread） | 抄，优先级最高 | 把子代理会话渲染成父会话里一张可折叠的线程 |
| 提及（@） | 抄语义，换成动作 | `@` = 一次待审批的 dispatch 请求，不是一条消息 |
| 未读 / 跟随 | 抄 | `seq` 已有，跟随订阅已有 |
| 分栏、快捷键、搜索 | 不值得先做 | 手机屏宽与单手场景都不成立 |
| 频道作为授权边界 | 不抄 | 权限挂在动作上，房间只携带上限 |

## 2. 非目标

- 不新增 `rooms.v1`（除非 §6 的 M0 撞到硬缺口，且只补那一处）。
- 不改已冻结的 [protocol-v1.md](protocol-v1.md)。
- 不做跨房间搜索、不做在线状态（presence）、不改推送语义。
- 不让手机执行任何模型调用或工具调用（[Remote/README.md](../ios/README.md) 的不变量）。

## 3. 核实结论

核实方法（可复现）：直接读本机真实的 durable 日志，不读二手类型声明。

```
cd ~/.dsh/sessions/--Users-zcl-code-iphone_remote_use_dsh--
zstd -dc session-<id>/session.v4.jsonl.zstd | grep -m1 '"user/message"'
```

**已核实 · 来源事实存在，粒度是"角色/种类"。** 一条真实的 `user/message` 形如：

```json
{"type":"user/message","seq":17,"data":{"content":[…],"source":{"kind":"user-approval"},"role":"user","id":"fde1ec00-…"}}
```

在一份真实日志里观察到的 `source.kind` 取值：`system-prompt`、`agent-instructions`、`skill-catalog`、`runtime-context`、`tool`、`model`、`user`、`user-approval`、`agent-message`、`subagent-settled`、`llm-verifier`。

**已核实 · 来源可以被命名，但那是调用方自己写的字符串。** 看板派发产生的 prompt 带 `"source":{"kind":"user","rpcId":"task-board-<uuid>"}`。`rpcId` 不是身份，是关联键——它告诉我们"这次是谁调的"，只有调用方愿意填时才有。

**已核实 · 有 agent 身份，没有客户端/设备身份。** 子代理发来的消息带完整身份：

```json
{"type":"user/message","seq":472,"data":{"source":{"kind":"agent-message","form":"relay","senderSessionId":"1aeb3698-…"}}}
```

结束通知是 `source:{"kind":"subagent-settled","form":"notice","summary":…}`。但事件里没有 client id、没有 device：**手机说的和桌面说的，除了 `rpcId` 之外不可区分**。

**已核实 · 唯一的子代理专属事件类型是 `subagent/catalog`，它只登记、不含内容。** 不存在逐条镜像子事件的类型。一份真实日志的 durable 类型集合：`turn/start`、`turn/end`、`step/start`、`step/end`、`user/message`、`system/message`、`assistant/message`、`assistant/attempt`、`tool/call`、`tool/result`、`request/header`、`request/context`、`approval/policy`、`permission/preset`、`model/selection`、`sandbox/mode`、`command/run`、`command/done`、`session/title`、`agent/inbox/spliced`、`llm/retry`。子代理是**另一个会话**：宿主侧走 `subagents/prompt`，打断走 `subagents/interruptByParent(childSessionId, parentSessionId, mode)`（[contract-dsh-api.md §3.1.8](contract-dsh-api.md)）。

**已核实 · 子代理的"对外发言"在父流里，"内部过程"不在。** 实测：起一个最小 subagent，再读父会话日志（测量时 615 条，比对窗口截到 seq 505）与子会话日志（32 条）。四条证据：

1. `subagent/catalog`（seq 462）是父日志里**唯一**的 `subagent/*` 事件，字段只有 `version` / `childId` / `childCreatedAt` / `mode:"continuable"` / `label`，不含内容；它也是父日志里**唯一**带 child/parent 作用域键的事件。
2. 那次派发的 `tool/result`（seq 464）返回的是**激活回执** `{"kind":"activation","subagentId":…}`，**不是**子代理的最后一条消息。
3. 子代理的回复后来作为一条 `user/message`（seq 472）进入父流，`source.kind:"agent-message"` 且带 `senderSessionId`；结束通知是 `subagent-settled`（seq 484）。
4. 子代理**内部**的过程不进来：子日志里的 11 个 call/id 标识，在父日志 seq 505 之前（即在我开始探查之前）**命中 0 个**。

所以：线程的头行、发言与结果行**不需要新协议**——父流里已经有"谁说的"（`senderSessionId`）与"说完了"（`subagent-settled`）。缺的只是子会话**内部过程流**（reasoning、逐条 tool/call）。

这部分数据也是现成的：子会话就是一份正常完整日志，只是宿主今天拒绝 follow（`session-not-followable`，`ProtocolV1.swift:182`）。要补的是**一条按 `parentSessionId` 读取子会话过程事件的管道**——不是数据，也不是整套房间协议。

方法教训（写在这里免得下次重踩）：用 grep 找一个标记，会把标记自己写进日志；父日志里那几次"命中"全来自我后续探查的 tool 参数。这类验证要靠结构（事件类型、作用域键、call id 集合），并把父日志按 seq 截断到探查开始之前再比对。

## 4. 线程：本次最该抄的一件

Slack 的线程解决的是"一条消息引来一串讨论，但不许它淹没频道"。我们有一模一样的问题，而且今天处理得不好：

`HistoryExplanation` 说得很直白——子代理的历史"不能从这台手机读"（`SessionHistory.swift:3-19`）。用户点进一个子代理会话，看到的是一块写着"读不到"的空白。

线程化之后，那块空白先消失一半、再全部消失（分两步，见 §9）：先是子代理的**发言与结束行**——它们本来就在父流里，带 `senderSessionId`；再是它的**内部过程**，那一步才需要一条读取通道。

- **锚点**：线程挂在派生它的那条 `tool/call` 的 `seq` 上，不是一个新消息容器。
- **默认折叠**，头行给三件事：agent 名（或 preset 名）、状态（跑 / 完成 / 失败）、代价（token 与时长）。
- **展开 = 订阅**：展开时才对子会话建立跟随，收起来就退订。手机不该为一个折叠着的线程付流量。
- **未读**：用 `seq` 判定，不新造已读状态机。
- **一个线程一个终止**：线程结束要有结果行（成功/失败/被拒），失败的线程不许静默消失。

## 5. 提及 = 一次动作

`@name` 只解析成**一次 dispatch 请求**：

- 成员已有活着的会话 → host 决定 steer 还是排队，并回一个可见的决定。
- 成员没有会话 → 生成一条待审批的 spawn 动作，卡片写明 preset、模型、权限上限、预估成本。
- 拒绝 = 零进程、零花费，房间里留一条"被拒绝"的系统消息。

## 6. 权限与安全边界（硬规则）

1. 房间/线程**不授予**权限，只携带上限。有效权限 = min(房间上限, 单次动作所需)。
2. 每一次 @ 派活都必须经 `approval.request` 过一遍人；沉默不是同意。**2026-10-18 被取代**：[plan-ios-agents.md](plan-ios-agents.md) 选择全自动派活，替代闸门是宿主侧花费硬闸，取舍见[该决策记录](../.agents/notes/proposed/feature/2026-10-18-ios-agents-directory.md)。本条保留为历史，不再作为约束。
3. 同一工作区同一时刻只允许一个成员持有写权，host 授予并排队，客户端显示谁拿着笔。
4. 系统消息由 bridge 铸造，agent 不得伪造来源。

## 7. 部门 = 名册分组 + 上限

部门不是新实体：就是 `Roster` 已有的按工作区分组（`Roster.swift:340-396`），外加一个 preset 列表与权限上限模板。落地形态与看板的卡上限相同，不新造机制。

## 8. 终止条件

每个房间/线程必须能回答留下什么：产物（一次 commit、一份文件、一条看板卡）或验收（走看板）。没有就不显示"完成"。

## 9. 实施顺序

- **M0a · 透出 + 只读线程的"发言与结果"**（不动任何裁定）。host 把 `source`/`role` 透进 `session.delta` 与快照；客户端据此把 `agent-message`（带 `senderSessionId`）与 `subagent-settled` 渲染成线程里的发言行与结束行。零写路径。
  - 证据：一次真实子代理会话的线程展开截图 + 该会话 `source.kind` 分布 + `senderSessionId` 在界面上可见。
- **M0b · 子会话的"内部过程"**（需要一条裁定变更）。新增按 `parentSessionId` 读取子会话过程事件的只读通道，或放宽 `session-not-followable`；线程展开时才订阅，收起即退订。
  - 证据：展开同一线程后出现子代理的 reasoning 与逐条 tool/call；收起后连接数回落到展开前。
  - 顺序上 M0a 可以单独上线：它只依赖已有事实，被否决也不影响 `source` 透出的价值。
- **M1 · 人发言到线程**。等同今天对某个会话的 `session.prompt`，只是入口在线程里。
- **M2 · @ 派活**。dispatch 请求 → 审批 → spawn。证据：批准后新会话出现在名册；拒绝后名册不变、零新增进程。
- **M3 · 部门与终止**。分组模板、写权串行化、产物/验收。

## 10. 风险与未决

1. **M0b 要动一条既定裁定**：`session-not-followable`（`ProtocolV1.swift:182`）。M0a 不碰它，M0b 必须放宽或旁路，这是唯一需要你点头的裁定变更。
2. **来源粒度只到种类**：要显示"这条是手机上说的"，现在做不到；需要 host 在透出时补一个客户端标识，否则只能显示"人说的"。
3. **帧预算**：线程把多会话内容塞进一条流，可能逼近 10 MiB 单帧上限；复用现有分页与裁剪裁定，不新造。
4. **成本可见性**：唤起 agent 的花费不显示，@ 就会退化成免费按钮。
5. **写权串行化没有实现证据**：单写者是设计断言。

## 11. 交付与证据（2026-10-18）

- **规格**：[protocol-v1.md §13](protocol-v1.md)。只追加：能力名 `subagent.thread.v1`、`user-message` 的可选 `actor`、新 delta kind `subagent`（`callId` 歧义即省略），并把 `hello.r.minor` 由 1 提到 2。
- **host**：`dsh-web` 已**本地合并进 `dev`**（快进，tip `824badf57`；两个提交是 `ff340d698` 实现与 `824badf57` 决策记录），临时分支与 worktree 已删除。合并后复跑：`pnpm test` 24 文件 / 273 测试绿，`pnpm typecheck` exit 0，`status --porcelain` 为空。
- **客户端**：本仓 `dff3f2e`。独立复核：`make check` 绿（结构校验通过 + 306 测试 / 40 套件）。
- **渲染证据**：模拟器截图 `Remote/build/screenshots/02-thread-expanded.png`，展开的线程显示"Thread probe / settled / 2 events"头行与其下两行子事件。
- **未验证**：本机桥仍答 `minor=1`，未跑"真 host 服务该能力 → 真手机"的端到端；一条连接同时持有父流与子流的广度未观察；真机未测。
- **行为收紧**：父会话在名册里解析不出的子会话，现在答 `session-not-followable` 且不打开流。
