# iOS 遥控器 · Agents 通讯录与派活（草案 v1，未实现）

状态：**未实现**。取舍与取代关系见 [Agent Note](../.agents/notes/proposed/feature/2026-10-18-ios-agents-directory.md)。本文件取代 [plan-ios-rooms.md](plan-ios-rooms.md) §6 第 2 条「每一次 @ 派活都必须经人批准」——用户明确选择了全自动派活，理由与被否备选记在那条记录里，此处不复述。

## 1. 结论

把「公司」落成看板上的一棵树，**不新造 Agent 实体，也不新增协议**。五条：

1. **成员 = 一张看板卡。** 角色的载体就是卡上已有的字段，不是新对象。
2. **部门 = tag**，部门章程就是该 tag 的 `promptPrefix`。部门不是节点，是标签加一行前缀，沿用 [plan-ios-rooms.md](plan-ios-rooms.md) §7 的结论。
3. **汇报线 = `parentId`。** 本机部署的上限是 **1 层**（§3.2），所以今天唯一成立的形状是「CEO 直挂成员，部门靠标签」；三层组织图要等宿主放宽深度。
4. **派活全自动**：交办即级联到底，外加定时巡检。手机不居中——CEO 跑起来时用什么工具派活是宿主侧的事，手机断线不该让全公司停摆。
5. **花费硬闸归宿主**（§7），界面只读。手机能做的事只有打断。

手机只承担四件事：通讯录（读）、建成员（写卡）、派活与观察（run/rerun/打断）、显示真值（含"宿主没在跑"这种真值）。

## 2. 非目标

- 不新增 Agent、房间、成员协议；不改 [protocol-v1.md](protocol-v1.md) 的方法集。
- 不让手机执行任何模型调用或工具调用（[Remote/README.md](../ios/README.md) 的不变量）。
- 不做在线状态（presence）自造、不做成员之间的即时消息。
- 不做部门父卡。原因不是偏好，是本机 `maxSubtaskDepth = 1`（§3.2）。
- 不在手机上确认高于默认的权限绑定——那条门宿主只认人在看板 UI 上的一次动作（§3.3）。

## 3. 核实结论

### 3.1 成员卡的字段级可达性

全部来自本仓已解码的线路形状，不读宿主类型声明。

| 概念 | 载体 | 读 | 写 | 证据 |
|---|---|---|---|---|
| 角色（预设） | `mode` | 是 | 是 | [BoardModels.swift:84](../ios/Sources/RemoteKit/BoardModels.swift)、[BoardAction.swift:129](../ios/Sources/RemoteKit/BoardAction.swift) |
| 脑子 | `model` / `reasoningEffort` | 是 | 是 | BoardModels.swift:88-89、BoardAction.swift:131-132 |
| 写权 | `permission` | 是 | 是（受 §3.3 约束） | BoardModels.swift:87、[BoardRules.swift:40-51](../ios/Sources/RemoteKit/BoardRules.swift) |
| 连续性 | `reuseSession` | 是 | 是 | BoardModels.swift:91,184、BoardAction.swift:133 |
| 部门 + 章程 | `tags[].name` / `.promptPrefix` | 是 | 是 | BoardModels.swift:37,47,53 |
| 汇报线 | `parentId` | 是 | 由宿主把门 | BoardModels.swift:78,175、BoardAction.swift:127,180 |
| 工作区 | `workspaceId` | 是 | 是 | BoardModels.swift:83、BoardAction.swift:128,181 |
| 定时 | `schedule{once,cron}` | 是 | 是 | BoardModels.swift:198-216 |
| 在岗 | 卡在 `running` 列 + `BoardPower.runningSessions` | 是 | 否 | BoardModels.swift:656-661 |
| 最近结果 | `executions[]`（宿主给每卡最后 10 次） | 是 | 否 | BoardModels.swift:82,159 |

`promptPrefix` 的语义由宿主定义：它被注入到每条带该 tag 的运行 prompt 之前。这就是"部门章程"能零协议改动落地的那一处。

### 3.2 三个部署真值（2026-10-18 16:00 本机 `board.snapshot` 实测）

| 真值 | 取值 | 后果 |
|---|---|---|
| `maxSubtaskDepth` | **1** | 「CEO → 部门 → 成员」三层建不出来。部门只能是 tag。 |
| `sessionDefaultPermission` | `danger-full-access` | 权限阶梯已到顶，手机可绑任一档（`workspace-write` 不被拒）。 |
| `armedSchedules` / 一张 cron 卡 | 2 / `runCount: 28`，含 `skippedReason: "missed"` | 定时巡检真的在跑；也真的会静默丢点。 |
| **Agent Teams 服务** | **不可用**。2026-10-18 实测：`task_board_run` 对 `teamRun` 卡直接拒绝，理由 `Agent Teams is unavailable in this deployment` | CEO 不能是 teamRun 卡。§3.4 里 `teamRun` 与 `reuseSession` 的取舍在本机无意义——前者根本跑不起来 |

同一次观测的看板规模：revision 3164，225 张卡（done 177 / failed 39 / archived 86）。这是"成员卡混在一张忙碌看板里"必须成立的分母——通讯录必须是策展过的少数，不能是把看板列表换个名字。

### 3.3 权限确认门（手机确实过不去）

[BoardAction.swift:207-209](../ios/Sources/RemoteKit/BoardAction.swift) 把 `confirm-permission` 列为**刻意缺席**：高于部署默认的权限绑定由人在看板 UI 上确认，桥不能代劳。`BoardRules.permissionReason` 因此宁可在界面上解释拒绝，也不发一次会被宿主扣住的写。

本机默认已是最高档，所以这条今天不阻塞。**换一台默认 `read-only` 的部署，全员 workspace-write 就要人先在桌面上逐卡确认**——这是这套方案唯一一处"手机做不到、必须回到桌面"的动作。

### 3.4 团队运行的两个真值（2026-10-18 只读核实）

核实对象是真正在跑的看板源码（`~/code/dsh-web/packages/dsh-task-board/src/`，经 `~/.dsh/profiles` 的符号链接挂载），不是文档措辞。

- **Lead 的 prompt 里只有子卡的标题。** `host-runner.ts:234-243` 的 `peerPromptPreamble` 在 team 分支只取 `peer.title`；`host-runner.ts:269-292` 的 body 是 `task.prompt || task.title`，即根卡自己的 prompt。子卡的 `prompt` 与 `description` **都不进 Lead 的上下文**：前者由 `host-service.ts:811-816` 单独发给该 teammate，后者全程不参与（两个文件里 `task.description` 零命中）。
- **`teamRun` 压过 `reuseSession`，且不报错。** `host-service.ts:649-653` 是 `const reuseSessionId = team ? undefined : await this.reuseSessionFor(...)`，注释写明团队运行总是新建 Lead 会话——复用旧会话会撞 teammate 名并让上一个 team 成为孤儿。两个字段可以同时存到一张卡上，没有组合校验。

## 4. 成员卡的定义

一张成员卡 = 一个岗位，不是一单活。

| 字段 | 成员卡上的取值 | 为什么 |
|---|---|---|
| `title` | 成员名 | 通讯录主键（人工命名，不做唯一性约束） |
| `prompt` | 章程：职责、边界、禁令 | 执行后冻结（§10 风险 1），正好——岗位说明书本就不该天天改 |
| `mode` | 预设 id | 角色 |
| `permission` | 见 §3.3 | 写权上限 |
| `workspaceId` | 该成员的工作区 | **全员 workspace-write 时必须各不相同**，见 §8 硬约束一 |
| `tags` | `agent` + `dept:<部门名>` | 通讯录分组与章程注入 |
| `reuseSession` | 单独跑的成员 `true`；带队的成员此项无效 | 连续性。与 `teamRun` 同开时被宿主静默忽略（§3.4） |
| `teamRun` | 有下属的成员为 `true` | 只有带子卡的成员才需要 Lead 形态；代价是它失去跨次记忆（§3.4） |
| `parentId` | CEO 卡的 id | 汇报线，本机只有一层（§3.2） |
| `schedule` | 巡检型成员挂 cron | 触发面之一 |

**CEO 是单跑卡，不是 teamRun 卡。** 这不再是取舍，是部署事实：本机没有 Agent Teams 服务，`teamRun` 卡一跑就被拒（§3.2）。所以 CEO 走单独跑那条路——`reuseSession: true` 给它跨次记忆，协调靠 `task_board_*` 工具读写子卡，子卡作为独立会话并发跑。原先"要协调还是要记忆"的二选一在本机不存在：只有记忆这一条路可走，协调降级成看板观察。**重新启用 teamRun 的条件**：该部署装上并挂载 Agent Teams 服务；那时再决定 CEO 要不要改成有 teammate 的形态。

**活不是改成员卡的 prompt，是建一张子卡。** 成员卡的 prompt 在执行后冻结，所以每单活落成 `parentId = 成员卡` 的新卡：它在执行前可以自由写 prompt，跑完进 `done`，下一次 run 成员卡时被跳过（宿主只并发跑未完成的子树），增量成立。

## 5. 界面

第 4 个标签，排在 Tasks 之后（用户明示）。只列成员，不列全部卡；旧名册保留为"全部会话"。

**本节描述的"成员 = 看板卡"已被 §12 取代**（用户定稿：名册归手机、Agent 是独立记录、会话是它的产物）。下面关于列表、详情与派活的说法保留为当时的形态记录；当前形态以 §12 为准。

- **列表**：按 `dept:` tag 分组，组内一行一个成员——名字、在岗（`running` 列或 `runningSessions > 0`）、最近一次结果（成功/失败/被拒）、时间。
  - 没有部门 tag 的成员归入"未分配"，不隐藏：隐藏会让建错的卡看起来不存在。
- **成员详情**：章程、角色与写权、最近 10 次执行记录、它的子卡（活）、三个动作：派活（建子卡并 run）、打断（`session.interrupt`）、停牌（`schedule.enabled = false`）。
- **宿主状态卡已删（用户要求）**：原来那张显示 `BoardPower.phase` 六种取值的卡不再出现在 Agents 页，理由与取舍见 [删掉 Agents 页宿主状态卡](../.agents/notes/implemented/simplification/2026-10-18-agents-host-card-removed.md)。`skippedReason` 仍留在成员行上——它是单卡的事实，不是宿主的全局状态。宿主睡着时 cron 不补跑（§3.2）这条仍然成立，只是不再由这一页承担告知。
- **四种如实态**：部署未开看板（`board-unavailable`）、桥未声明 `board.v1`、成员卡不合法（缺 `mode` 或缺 workspace）、宿主睡着。
- **工程约束**：`Whale.xcodeproj` 逐个枚举 App 源文件，新增视图文件要重生成工程；能写进现有文件就先写进去（同 [subagent 线程](../.agents/notes/implemented/feature/2026-10-18-ios-subagent-threads.md) 的取舍）。

## 6. 派活流程

两条触发、一条终止规则。

**交办（人 → CEO）**：人在 CEO 成员下建一张活卡，写清这一单，然后 run CEO 卡。CEO 是 `teamRun` 卡，宿主为它的每张子卡起一个 teammate 会话；已在 `done` 的子卡不重复跑，所以每次 run 只处理新活。

**Lead 只看得到标题，读不到任务书。** 子卡的 `prompt` 发给 teammate，不发给 Lead；`description` 谁也不发给。所以活卡的 `title` 必须自己写清"这一单是什么"，CEO 只能靠看板工具去读细则（§3.4）。本机没有 Agent Teams，CEO 是单跑卡：它**有**跨次记忆（`reuseSession`），但没有 teammate，只能观察子卡的执行记录。

**巡检（CEO 自发）**：CEO 卡或部门巡检卡挂 cron。宿主睡着错过的点会被记成 `missed` 并跳过，不补跑——这不是缺陷，是既定语义，界面照实显示。

**终止**：每张活卡自己结算（成功/失败/被拒），失败的活不许静默消失；成员卡的报告是汇总，不是替代品。没有任何产物的活只能记失败，不能记完成。

**但"结算"不等于"交付"（2026-10-18 实测）。** 一次真实运行里，子卡 22 秒 `succeeded`，父卡却只看得到 `succeeded`——子卡的答案是它自己会话里的一条消息，卡的 `description` 仍是空的。CEO 当时自己重读代码收了尾。所以活卡的章程必须写明"把结论写回卡的 `description`，或落到一个文件"，否则父卡拿不到任何产物。

## 7. 花费硬闸（宿主侧）

现状：手机上看不到成本——token 是否已在线上**未核**，这是本期唯一需要先测的事。

闸门形态：宿主在执行前检查预算，超额拒绝。协议**可能零新增**——拒绝可以走已有的 `board-refused` 原文穿出（[protocol-v1](protocol-v1.md) §12 既有语义），客户端按原文提示、不另造码表；只有需要让界面提前显示剩余预算时，才在 `board.options.meta` 追加一个只读块，缺省即"无闸"。

依赖：跨仓 `dsh-web`（看板插件与桥），不在本仓。本仓只消费结果。

**已实现（2026-10-18），但未合入、未启用。** `dsh-web` 分支 `feat/task-board-spend-gate`，提交 `8ce579da3`（19 文件，+685）：上限是看板全局设置 `spendBudgetTokens`，**默认 0 = 无闸**，两道闸分别在 `host-service.ts` 的 `applyBoardAction`（手机/模型触发）与 `host-ledger.ts` 的 `openScheduled`（cron 触发）——只焊一处会变成"手机能拒、定时照跑"。拒绝文本走既有 `board-refused`，协议零新增。口径是 token 不是钱：`dsh-usage` 账本只对 DeepSeek 官方路由计价，其余路由 `cost` 恒 0，金额闸在那些路由上永不触发。三条已知边界：读的是**整个宿主**的今日用量（设低了会立刻全拒）、账本 3 秒防抖窗口内可越线、`dsh-usage` 未挂载时 fail-open。启用需要三步：合并该分支 → 重启宿主 → 在看板设置里填上限。

## 8. 你这三个选择带来的两条硬约束

**一、全员写权不等于全员写同一个目录。** 无人值守 + `workspace-write` 意味着多个成员可能同时改同一个 checkout；本仓恰好有一条规则就是为了防这件事（共享 checkout 的 HEAD 与索引会被并发写踩坏）。所以"全员可写"要落到**每个成员卡钉死自己的 `workspaceId`**，且章程必须禁掉破坏性 git（`AGENTS.md` 已规定这类要授权）。不补这条，上线第一天就会毁掉一个工作树。

**二、定时巡检只在宿主醒着时成立。** 宿主合盖那晚不补跑。界面必须显示 `BoardPower.phase` 与 `skippedReason`，否则"CEO 每天上班"是假的。

诚实边界：**硬闸卡得住钱，卡不住破坏。** 所以"全员可写"的真正安全边界是工作区隔离加章程禁令，不是那个花费闸。

## 9. 实施顺序

四期，每期都能独立上线并留下证据；M4 不在本仓。

- **M1 · 只读通讯录**（零 host 改动）。拆两半，前一刀可 `swift test` 验，后一刀要 xcodebuild：
  - **M1a** 在 `RemoteKit` 里把 `BoardSnapshot` 折成「部门 → 成员 → 在岗/最近结果」的纯值，含稳定排序与"未分配"桶。无 UI、无网络。
  - **M1b** 加第 4 个标签与视图（排在 Tasks 之后），只读渲染 M1a 的结果。
  - 验收：成员行数与看板里带 `agent` tag 的卡数一致；没有部门 tag 的成员落在"未分配"而不是消失；`phase` 与 `skippedReason` 在界面上可见。
- **M2 · 建成员与写章程**。`create`/`update` + `tags.promptPrefix` + 钉 `workspaceId`；缺 `mode` 或缺 workspace 的表单一律拒绝并说明原因，不发会被宿主扣住的写。
- **M3 · 派活与级联**。建子卡 + `run`/`rerun` + 打断。前置检查点是 §10 风险 2 的两条未验证事实。
- **M4 · 宿主侧花费硬闸 + 巡检醒目化**。跨仓 `dsh-web`，协议可能零新增（§7）。

## 10. 风险与未决

1. **成员卡 prompt 冻结**（first run 之后）。若某个成员需要"每次活都换一段任务书"，那条路不存在——必须用子卡。这是本方案与"给员工发消息"最不像的地方。
2. **Lead 只拿到子卡标题**（已核实，§3.4）：派活的可用性取决于两件事——活卡的标题写得够不够清楚，以及 Lead 会不会真的用看板工具去读细则。后者只能靠一次真实团队运行实测。
3. **成本不可见**（§7），在硬闸落地前，全自动等于一个看不见花费的按钮。
4. **成员卡没有唯一性约束**：同名、同部门重复卡都会出现。通讯录按 id 渲染，重名要能被看见。
5. **`reuseSession` 与 `teamRun` 不能兼得**（已核实，§3.4）：同开时宿主静默忽略前者。所以"成员既有记忆又能带队"在卡上不成立，必须二选一。
6. **深度 1 是部署配置，不是规格**：宿主上限是 3，本机配的是 1。写死"只有两层"会把配置当契约。

## 11. 完成判据

- 成员数固定可见，且与看板里的成员卡数一致（不多不少）。
- 每次派活产生一条真实执行记录；被拒后零进程、零花费。
- 一眼能看出宿主是否在上班（`phase` + `skippedReason`，不是绿点）。
- 一张硬闸能停住全公司。
- 每个成员能回答"留下了什么"：一次 commit、一个文件，或一张验收卡。

§9 M1 验收与本节"一眼能看出宿主是否在上班"这两条，已被 [删掉 Agents 页宿主状态卡](../.agents/notes/implemented/simplification/2026-10-18-agents-host-card-removed.md) 取代：手机不再显示 `BoardPower.phase`，`skippedReason` 仍在成员行上。

## 12. Agent 记录模型（2026-10-18 用户定稿，未实现）

用户拍定：名册**归手机**（后续做云同步）、记录里**什么都放**、会话**默认继承记录、可单会话覆盖**。这取代了此前"成员 = 看板卡"的建模——看板从此只是 agent 自己用的工具，不再是成员的载体。

### 12.1 记录的形状

每个 Agent 一条记录，独立于任何会话：

| 字段 | 含义 | 备注 |
|---|---|---|
| `id` | 本地身份 | 与会话 id 无关，会话可以换、身份不变 |
| `name` / `department` | 名字与部门 | 部门从 tag 升级为记录字段 |
| `presetID` | 预设（如 `liangshen`） | 从 `presets.list` 选，不手打 |
| `model` / `reasoningEffort` | 脑子 | 缺省即宿主默认 |
| `permission` | 写权 | 受 `BoardRules` 阶梯约束 |
| `workspaceID` | 工作区 | 决定"它在这台机器的哪里干活" |
| `charter` | 身份与边界 | 不再是卡上被冻结的 prompt，是记录里可改的文本 |
| `sessions` | 会话引用列表（新→旧） | 每条可带 `overrides`（模型/写权），缺省即继承记录 |
| `schemaVersion` | 存储版本 | 云同步的前提 |

存放：应用容器内一份 JSON（不是 UserDefaults 的散键），原子写、可导出。这样将来做同步时同步的是一个整体，而不是几十个散键。

### 12.2 必须一起做的三件事

1. **一次性导入**：扫描看板上带 `agent` 标签的卡，为每张生成一条记录（预设取卡的 `mode`，名册可达时按 `presets.list` 核对该 id 仍在册且未标 `broken`；写权取 `permission`、部门取 `dept:` 标签、会话取最近执行的 `sessionID`）。否则用户现有的成员会在切换那天凭空消失。
2. **雇一个 = 建会话 + 写记录**：`session.create`（带 `agentPreset`）→ 拿 `sessionId` → 写入记录的 `sessions`。这是 §17 那个通道的第一个真实用处。
3. **会话的展示顺序**：记录的 `sessions` 顺序即折叠条的顺序；新建的插到最前。

### 12.3 为什么云同步决定存储形态

用户要"后续做云同步"，所以存储从第一天就得是**一份带版本的整体**，而不是散落在 `UserDefaults` 的键。同步的是这份 JSON；冲突策略留到真正做同步时再定，但 `schemaVersion` 与稳定的 `id` 必须现在就位，否则将来迁移要猜。
