# Whale 功能手册 · 每个能力在手机上如何表现

<p align="center">
  <strong>以 iOS 客户端为基准的功能行为参考</strong><br>
  <em>会话流 · 多代理 · 微前端 · 系统集成 · 自适应布局 · 账号与同步 · 多宿主</em>
</p>

本文逐项说明 Whale 作为 DeepSeek Harness (DSH) 遥控客户端的功能行为，供实现、验收和回归时对照。它以 iOS 实现为准；Android 遵循同一套协议，界面组织不同，见 [android-architecture.md](android-architecture.md)。

- **看概览：** 功能一览在[根 README](../README.zh-CN.md#功能)。
- **查线路细节：** 方法名、载荷与错误码以 [protocol-v1.md](protocol-v1.md) 为准。
- **对照代码：** 第 8 节的矩阵列出每项功能对应的类型。

<div align="center">

[会话流](#1-实时智能体交互与会话流-live-conversational-remote-control) · [多代理](#2-多代理协作与组织管理-multi-agent--organizational-workflows) · [微前端](#3-受控微前端交互微界面-interactive-ui-surfaces--uiv1) · [系统集成](#4-深度系统原生生态集成-ios-platform-integration) · [自适应](#5-多形态与自适应视觉设计-adaptive-form-factors--visuals) · [账号与同步](#6-账号加密与云端同步-account-security--sync) · [多宿主](#7-多主机切换-multi-host-switching) · [功能矩阵](#8-功能特性矩阵与系统能力对照表)

</div>

## 1. 实时智能体交互与会话流 (Live Conversational Remote Control)

Whale 围绕高吞吐、低延迟的智能体（Agent）流式对话场景设计，完整实现从底层数据帧消费、增量渲染防抖，到复杂思考链与富工具卡片呈现的全链路交互闭环。

```text
+----------------------------------------------------------------------------------------------------+
|                               Live Conversational Streaming Pipeline                               |
|                                                                                                    |
|  [ WebSocket Protocol v1 ] ---> [ SeqTracker: Deduplicate & Sort ]                                 |
|                                                  |                                                 |
|                                                  v                                                 |
|                         [ StreamCadence: Buffer & Pacing to 120Hz ]                                |
|                                                  |                                                 |
|            +-------------------------------------+------------------------------------+            |
|            |                                     |                                    |            |
|            v                                     v                                    v            |
|   DeltaKind.reasoning                     DeltaKind.text                      DeltaKind.toolCall   |
|   (Thought Window)                     (RowMerge -> Transcript)                 (ToolCardView)     |
|   - Fold on first token                - Smooth Markdown render               - Inner call decode  |
|   - Real-time stopwatch                - Code syntax highlight                - Diff/match blocks  |
|   - Fullscreen reading                 - ScrollFollow stickiness              - RunStateDot status |
+----------------------------------------------------------------------------------------------------+
```

### 1.1 逐 token 高性能实时流式响应与渲染机制
- **Protocol v1 全双工流式传输规范**：客户端与 DSH 宿主建立基于 WebSocket 的长连接，在协议握手阶段声明 `session.stream.v1`、`session.snapshot.trim.v1` 等关键能力标签，订阅来自宿主的 `session.delta` 实时增量广播与 `session.event` 离散状态事件。
- **细粒度增量数据类型体系 (DeltaKind)**：
  - `DeltaKind.text`：智能体面向用户的正文增量流，支持逐片段追加。
  - `DeltaKind.reasoning`：思考推理链的逐步生成流，支持从模型直接读取思维演进。
  - `DeltaKind.toolCall`：智能体发起的工具调用指令帧，包含工具名称、调用标识与入参片段。
  - `DeltaKind.toolResult`：工具在宿主执行完毕后回传的执行结果数据。
  - `DeltaKind.usage`：当前 turn 实时消耗的上下文 token 读数（涵盖输入 token、输出 token、缓存读取与写入计数）。
- **流式节奏律动器 (StreamCadence)**：针对 iOS 屏幕 120Hz ProMotion 高刷新率特性量身定制。避免底层每秒数十次突发 token 帧直接冲击 SwiftUI 视图树引发的频繁重排与发热。采用高性能环形缓冲区，将微小增量以稳定的视觉节奏解耦分发，达成既丝滑流畅又极度省电的打字机流式渲染体验。
- **消息保序与去重引擎 (SeqTracker & RowMerge)**：每个流式事件均严格携带单调自增序号 `seq`。`SeqTracker` 负责严格保证数据帧顺序消费并静默过滤重放包；`RowMerge` 将连续同一角色的文本增量原子化合并至当前转录行，保障跨网络抖动下的转录视图幂等性与一致性。
- **多级转录缓存架构 (TranscriptStreaming & TranscriptCache)**：结合内存活跃区与磁盘本地轻量持久化，会话退出或切后台后瞬时冻结转录快照，重新进入时实现零等待秒开。

### 1.2 思考推理折叠区 (Thought Window / Reasoning Rows)
- **首 Token 瞬时折叠策略**：当检测到底层流式数据首个 `reasoning` 增量帧到达时，转录行立即生成思考区域并默认收拢为紧凑胶囊行，彻底避免长思考过程（如 DeepSeek-R1）在手机窄屏上将对话历史推离视口。
- **折叠行流光状态机**：思考进行中呈现蓝色动态呼吸光效与实时计时器；点击可原地平滑展开，以低对比度等宽排版展示正在高速生成的思维推导过程。
- **沉浸式全屏阅览**：对于复杂长链推理，支持一键呼出沉浸式全屏阅读浮层，提供专注排版、段落导航与一键复制思维链文本功能。
- **完成态耗时度量沉淀**：推理结束后，胶囊行自动转为沉淀态，固定展示最终思考耗时（如 `Thought for 18.4s`）与推理生成的 token 总量，保持会话流精炼清爽。

### 1.3 结构化工具调用卡片 (ToolCard & ToolPresenters)
- **工具家族分类识别体系 (ToolKind)**：底层工具名称在客户端被归一化映射为面向操作者的语义家族：
  - `command`：终端命令行（`bash`、`bash_persistent`、`pwsh`、`pwsh_persistent` 等）。
  - `code`：代码沙箱执行器（`run_code`）。
  - `read` / `readImage`：文件与图像读取（`read`、`read_image`）。
  - `edit` / `write`：文件精准修改与覆写（`edit`、`str_replace_editor`、`write`）。
  - `search` / `findFiles`：内容正则匹配与文件路径匹配（`grep`、`glob`）。
  - `webSearch`：网络多源检索（`web_search`、`advanced_search`、`multi_search`、`research`）。
  - `question`：交互式提问（`ask_user_question`）。
  - `todos`：任务清单更新（`todo_write`）。
  - `skill`：能力包载入（`skill`）。
  - `subagent`：子代理分派与衍生（`subagent`、`subagent_fork`）。
  - `cua`：计算机使用代理系列原生桌面操控指令（`cua_driver_native__* `）。
  - `jobOutput` / `jobList`：长驻后台作业状态与输出读取。
  - `other`：未识别扩展工具保留原始名称展示。
- **代码内省探测引擎 (Inner Tool Calls)**：在执行 `run_code` 沙箱代码时，`ToolPresenters.innerCalls` 与 `SourceScan` 静态解析执行体内动态调用的子工具（如 `tools.bash`、`tools.edit`、`tools.cua_driver_native__click`），并在卡片外层呈现多级嵌套的调用子项，直观透传代码意图。
- **富语义专业展示块 (ToolBlock)**：
  - 差异高亮比对块 (`diffHunks`)：针对 `edit` 与 `str_replace_editor` 输出，自动计算并渲染语法着色的红绿代码 Diff 块。
  - 匹配高亮块 (`matchGroups`)：针对 `grep` 检索，将匹配到的行号、上下文及命中的关键词以高对比度背景高亮呈现。
  - 代码视窗与路径剪裁：展示前置路径缩写、语言模式自动探测、行号标记与终端退出码标注（`exit 0`）。
- **运行状态指示器 (RunStateDot)**：卡片头部搭载运行状态微指示点，绿色呼吸光晕表示正在执行（`running`），实心沉淀绿色表示执行成功（`ok`），报警红色表示执行异常（`failed`）并透出错误详情；右侧实时刷新累计耗时（精确至 0.1s）。
- **默认折叠与按需展开**：遵循信息密度治理规范，所有工具卡片不论是运行中还是已完成，初始状态均保持折叠，仅透出单行操作概要（Summary），点击头部按钮平滑展开完整输入参数与执行日志。

### 1.4 原生交互式提问卡片 (QuestionCard)
- **智能体提问动态拦截**：智能体调用 `ask_user_question` 时，服务端下发携带 `questions.v1` 协议特征的 `QuestionRequest`，转录流暂停生成，原地唤起交互卡片。
- **多样化输入模型支持**：
  - 单选题 (Single Select)：互斥单选列表，推荐项置顶并附带 `(Recommended)` 徽章。
  - 多选题 (Multi Select)：复选状态联动，支持组合选择多个技术路径。
  - 自由自定义输入 (Custom Input)：内嵌文本输入框，用户可键入非预设的补充意图。
- **单选与多选自定义输入语义隔离**：
  - 单选场景下输入自定义内容时，自动清空当前选中的选项，以输入的 `custom` 文本作为独占应答提交给宿主。
  - 多选场景下输入自定义内容时，自定义文本作为附加补充项，与勾选的选项数组共同打包提交。
- **快捷跳过与关闭**：支持跳过当前问题（以空答案提交，解除智能体阻塞）或撤销关闭；若包含多个子问题，支持卡片内轮播切换作答。
- **键盘防遮挡动力学**：卡片与 iOS 键盘升降引擎深度绑定，根据可用视口高度自适应设定 `maxHeight`，软键盘升起时自动调整卡片滚动区域，确保输入框与提交按钮始终处于单手黄金触控区。
- **原子结算与历史归档**：点击提交后，客户端向宿主发送 `questions.answer` 协议帧，卡片瞬时从活动输入态结算为静态问答记录行，不可重复修改。

### 1.5 多模型动态切换 (Model Chip)
- **极简 44pt 输入控制栏 (ComposerControlBar)**：位于会话底部输入框下方，采用无冗余图标设计，模型切换胶囊 (Model Chip) 紧邻发送键部署，符合拇指人机工效。
- **授权路由动态拉取**：从 DSH 宿主的 `session.models` 端点实时拉取已授权的完整模型路由矩阵，包含 Provider、Model ID 及允许的推理力度集合（Reasoning Effort）。
- **模型切换半屏浮层**：点击 Model Chip 唤起选择菜单，按供应商分组展示模型，支持一键切换全局模型（如 `magpie/ollama-cloud/deepseek-v4.1-flash:1017`、`magpie-anthropic/factory/claude-opus-5-5`、`magpie/antigravity/gemini-3.8-flash` 等）。
- **推理力度阶梯调节**：针对支持动态推理的模型，展开调节分段控制器（`low` / `medium` / `high` / `max`），即时影响下一次智能体迭代的深度思考预算。
- **转录中途调度安全**：当当前会话处于执行中时，全局会话权限模式被锁定，但模型切换保持可用，所选路由将无缝绑定并生效于即将发起的下一轮 prompt。

### 1.6 会话控制与深度历史回溯
- **一键终止与打断 (Interrupt/Cancel)**：当智能体正在流式输出或执行长耗时工具时，发送键自动变换为终止键；点击下发 `session.interrupt`，毫秒级终止宿主正在运行的进程或模型推理，转录流以终止态安全收口。
- **智能触底跟随引擎 (Scroll Follow)**：
  - 自动吸底：在智能体快速输出时，转录列表保持顺滑自动滚屏，视口始终锁定最新生成的 token。
  - 人工干预打断：用户手指向上滑动翻阅历史的瞬间，吸底行为立即挂起，保证阅读上下文稳定。
  - 恢复吸底：当用户向下滑动至底部，或用户在输入框发送新消息时，吸底引擎重新激活并平滑过渡。
- **深层历史分页增量加载 (Deep History Pagination)**：
  - 会话初始化时采用精简快照 (`session.snapshot.trim.v1`)，仅拉取最近的有限转录行以保证极致首屏打开速度。
  - 向上回滚触及顶部阈值时，自动触发 `session.history.deep` 请求，每次拉取前序 50 条历史事件。
  - 客户端基于单调序号 `seq` 执行严格的区间校验与去重拼接，避免历史追加过程产生视觉跳跃或数据重复。

### 1.7 话题线程与分支衍生 (Topic Threads & Session Fork)
- **话题线索沉淀账本 (TopicThreadLedger)**：客户端本地结构化记录会话衍生关系，保存话题线程的 `id`、`parentSessionId`、截断点序列号 `atSeq`、初始标题 `title` 及创建时间戳。
- **任意节点会话分支 (Session Fork)**：
  - 在转录流的任意用户或智能体消息气泡上长按，可选择「分叉会话 (Fork Session)」。
  - 客户端向宿主发送携带 `parentSessionId` 与指定消息 `seq` 的 `session.fork` 指令。
  - 宿主从源会话该序列号处切断并派生出全新的独立 Session，继承前序对话历史与环境上下文，使用户能够并行探索不同的技术方案而完全不污染主会话上下文。

---

## 2. 多代理协作与组织管理 (Multi-Agent & Organizational Workflows)

Whale 超越了单一会话控制器的定位，完整提供了对多智能体协作、分布式任务看板、小队编排与团队协作频道的移动端掌控力。

```text
+----------------------------------------------------------------------------------------------------+
|                                  Multi-Agent & Kanban Architecture                                 |
|                                                                                                    |
|  [ Task Board (5 Columns) ] <========> [ BoardStore ] <========> [ Host board.action ]            |
|    - backlog / todo / running / done / failed                                                      |
|    - BoardSchedule: once (timestamp) | cron (5-field + timezone)                                    |
|    - Subtasks tree: parentId recursive hierarchy                                                   |
|                                                                                                    |
|  [ Squads Orchestration ]   <========> [ SquadsStore ] <=======> [ Host squads.v1 ]                |
|    - Squad Definition (leadPreset, goal, workspace)                                                |
|    - Members Roster (preset, permission, model, brief)                                             |
|    - MemberRunSheet: run single member directly                                                    |
|                                                                                                    |
|  [ Subagent Threads ]       <========> [ WorkCardRow ] <=======> [ Drill-down Viewport ]           |
|    - Fold subagent executions into main transcript rows                                            |
|    - Tap into isolated session transcript with full tool steps                                     |
+----------------------------------------------------------------------------------------------------+
```

### 2.1 子代理嵌套线程与上下文钻取 (Subagent Threads)
- **Slack 风格父子线程呈现**：当主智能体调用 `subagent` 或 `subagent_fork` 启动下属子代理执行独立任务时，主转录流并不倾泻子任务的大量中间细节，而是收拢为一条紧凑的 `WorkCardRow` 卡片行。
- **角色标识全息识别 (MessageActor)**：清晰标识消息发言方类型，严密区分人类指令 (`human`)、智能体协同消息 (`agent`) 与宿主系统事件 (`system`)，并保留原始发言者的会话 ID 与角色标签。
- **下钻沉浸式独立视口 (Drill-down Viewport)**：
  - 点击子代理卡片行，直接推入专属的独立子代理会话转录页。
  - 完整呈现该子代理专属的 Task Brief、完整工具链执行过程、中间推理步骤与上下文输出。
  - 支持在子代理视口内直接输入追问或通过 `send_message` 补充调度指令。
- **执行沉淀与父级回填**：子代理完成后，其最终产出结构与总结报告被自动打包作为结果事件沉淀回主会话，卡片状态同步置为成功完成。

### 2.2 任务看板全生命周期治理 (Task Kanban Board)
- **标准五状态列拓扑 (BoardColumn)**：严格遵循宿主端任务状态机规范，提供五大看板列：
  - `backlog`：待规划储备池。
  - `todo`：就绪待执行队列。
  - `running`：当前正在被智能体执行的活跃任务。
  - `done`：已通过验收成功交付的任务。
  - `failed`：执行失败或异常终止的任务。
- **乐观更新与网络对账 (Optimistic Updates & Reconciliation)**：
  - 在移动端执行拖拽移动列、编辑任务内容、归档或删除时，`BoardStore` 立即应用本地乐观更新，卡片瞬间归位，操作无延迟感。
  - 后台异步向 DSH 宿主发送 `board.action` 事务请求；若网络失败或宿主校验拒绝，本地状态自动优雅回滚并提示具体冲突原因。
- **全功能计划任务引擎 (BoardSchedule)**：
  - 一次性定时运行 (`once`)：支持指定未来精确到毫秒的时间戳触发执行。
  - 周期性定时运行 (`cron`)：支持标准五段式 Cron 表达式（分、时、日、月、周），原生适配 IANA 时区解析（如 `Asia/Shanghai`）。
  - 最大执行次数限制 (`maxRuns`)：支持设置任务循环执行上限，达到次数后自动归档停止。
- **父子任务层次化树形关联**：任务支持通过 `parentId` 构建多层级依赖树，卡片可原地展开下属子任务列表（Direct Subtasks），层级汇总计算子任务完成百分比。
- **任务级覆盖配置 (Execution Overrides)**：在创建或编辑任务时，支持细粒度覆盖全局默认参数：
  - 工作区绑定 (`workspaceId`)。
  - 代理预设模式 (`mode`)。
  - 权限等级安全锁 (`permission`)：三档精确控制（`read-only` / `workspace-write` / `danger-full-access`）。
  - 模型与推理力度覆盖 (`model` / `reasoningEffort`)。
  - 会话复用开关 (`reuseSession`) 与持续目标驱动开关 (`goalRun`)。
- **验收门禁治理与外部回填**：
  - 验收异常复位 (`reset-verification`)：当任务因外部网络超时、鉴权异常等环境原因卡在运行门禁时，一键清除异常标志，触发重新判定。
  - 外部结果注入 (`record-external-outcome`)：允许非宿主环境的外部智能体或人工审查员将外部执行结果（成功/失败）与审查摘要正式记入看板历史账本。

### 2.3 小队与智能体名册 (Squads & Agent Roster)
- **全局智能体名册 (Roster)**：集中列举宿主环境所有已注册的智能体（Agent Presets），展示各预设的模型绑定、工具权限范围、人设描述及能力标签。
- **小队拓扑定义与协同编组 (Squads)**：
  - 小队元数据：统一管理小队标识、显示名称、职责目标与专属宿主工作区绑定。
  - 领队预设 (`leadPreset`)：指定领队智能体，作为全队任务接收与任务分解的分发中枢。
  - 成员阵容角色清单 (`members`)：精确编排每位组员的显示名称、代理模式预设、运行权限范围、固定模型路由以及成员专属系统提示词 (`brief`)。
- **成员级独立排期派发 (MemberRunSheet)**：无需唤起整队，在名册中可选择单个小队成员，弹出派发面板并填入针对该成员的首条指令 (`firstMessage`)，即可启动单一成员的独立专项会话。
- **整队领航协同启动**：调用 `squadsRunSquad` 一键唤醒整支小队，系统以 `leadPreset` 创建顶层领队 Session 并将宏观目标 (`goal`) 注入系统上下文，由领队智能体自动调度各专业成员并发执行。

### 2.4 团队协同中心 (Team Hub)
- **端到端团队协作协议 (TeamHubProtocol)**：基于标准协议版本 `1.0.0`，集成 RESTful API 与长连接 WebSocket 通道，打通团队多人协同与任务派发。
- **团队协作频道 (Team Channels)**：支持团队成员在公共或私有频道内发起技术讨论、共享智能体交付成果与代码片段。
- **成员句柄与智能体 @ 提及 (Mention Handles)**：在消息流中支持键入 `@` 呼出成员与智能体列表，被提及方可实时收到高优先级推送通知与收件箱未读指示。
- **未读消息待办收件箱 (Team Inbox)**：聚合与本人相关的所有未决提问、未读评论、任务指派提醒与系统审批工单，点击卡片直接下钻至上下文页面。
- **工单流转与看板镜像联动 (Team Issues)**：
  - `TeamIssueListView` 与 `TeamIssueDetailView` 原生呈现团队问题工单全生命周期（创建、认领、指派、关闭）。
  - 支持将工单镜像发布至 DSH 任务看板，由后台指定的智能体小队自动认领并执行，工单详情页实时回显智能体执行进度与产出。

---

## 3. 受控微前端交互微界面 (Interactive UI Surfaces / ui.v1)

Whale 开创性地将受控 Web 微前端引入智能体即时对话中，使智能体能够动态下发富图形化交互界面，形成真正的人机混合决策闭环。

```text
+----------------------------------------------------------------------------------------------------+
|                                    ui.v1 Interactive Life Cycle                                    |
|                                                                                                    |
|  Agent calls ui.present                                                                            |
|          |                                                                                         |
|          v                                                                                         |
|  Host sends ui.request (HTML payload <= 256 KiB)                                                   |
|          |                                                                                         |
|          v                                                                                         |
|  Whale instantiates UISurfaceCard (status: open) via UISurfacePool (LRU <= 3 WebViews)             |
|          |                                                                                         |
|          v                                                                                         |
|  User interacts: webkit.messageHandlers.dshui.postMessage({type, payload <= 8 KiB})                |
|          |                                                                                         |
|          v                                                                                         |
|  Whale intercepts & sends ui.event via WebSocket                                                   |
|          |                                                                                         |
|          v                                                                                         |
|  Card status flips to settled (Frozen read-only), tool completes and yields payload back to Agent  |
+----------------------------------------------------------------------------------------------------+
```

### 3.1 ui.present 微前端原生流式卡片化渲染
- **动态界面下发机制**：智能体在需要复杂输入（如多维度参数配置、复杂表单提交、图表交互或可视化确认）时，调用宿主提供的 `ui.present` 工具，将一段自包含的 HTML/CSS/JavaScript 界面声明为卡片载荷。
- **原生内嵌一等公民**：通过 `UISurfaceCard` 与 `UISurfaceView`，将微界面无缝嵌入 SwiftUI 转录流中，表现为拥有圆角、原生边框与阴影的原生卡片。
- **严格安全沙箱策略 (UISurfacePolicy)**：
  - 页面体积上限：单次下发的 HTML 文本严格限制在 256 KiB 以内，超限直接在客户端层拒绝加载并标记为异常。
  - 网络与子资源管控：沙箱通过 WebKit 内容规则强力拦截外网非安全请求，仅允许内联资源（`data:`、`blob:`）与安全资源（`https:`），杜绝本地文件读取 (`file:`) 与明文通信 (`http:`)。
  - 禁止跨文档跳转：彻底禁用顶层导航、`window.open` 以及带有 `target="_blank"` 的链接跳转，微前端被永久隔离在当前卡片容器内部。

### 3.2 双向 WebKit postMessage 交互事件闭环
- **唯一受控通信通道**：页面运行环境中仅注入单一专属的消息句柄：
  ```javascript
  webkit.messageHandlers.dshui.postMessage({ type: "submit", payload: { ... } });
  ```
- **载荷体积严格封顶**：用户在微界面中完成操作后触发的事件载荷（`payload`）严格限制在 8 KiB 以内，防止异常脚本泛洪冲击宿主。
- **端到端闭环结转**：
  1. 用户在卡片内点击按钮、提交表单或调整可视化控件。
  2. WebKit 宿主拦截该原生消息，解析校验后封装为 `ui.event` 协议数据包。
  3. 数据包通过 WebSocket 长连接即时送达 DSH 宿主。
  4. 宿主将该事件载荷直接作为此前阻塞中的 `ui.present` 工具调用的确定性返回值交还智能体，智能体根据结构化数据继续后续推理。

### 3.3 一次性结算与 UISurfacePool 内存防爆机制
- **二态状态机演进**：
  - `open` 状态：卡片处于可交互状态，允许用户操作内部表单、滚动图表与触发提交。
  - `settled` 状态：一旦发生提交行为，或客户端收到宿主广播的结算确认帧，卡片立即冻结为结算态；此时禁用所有表单输入与按钮响应，转为静态历史凭据。
- **历史记录保真还原**：退出会话或重新启动 App 后，重载的历史卡片根据缓存快照以 `settled` 状态展示其最终渲染外观，保证会话全链路历史的完整性与一致性。
- **视口感知 LRU 缓存池 (UISurfacePool)**：
  - 由于长对话可能包含数十个微前端卡片，无限制创建 WebKit 渲染进程（WebProcess）会导致 iOS 系统发生前台内存泄漏并遭遇 OOM 强杀。
  - `UISurfacePool` 硬性限定活跃的 WebKit 页面实例上限为 3 个（`defaultCapacity = 3`）。
  - 基于视口可见性动态管理：当卡片滚出屏幕可视区时，其底层的 WebProcess 被平滑回收；当卡片滚回视口时按需复用与重新恢复，在保证 60/120fps 顺滑滑动的同时将内存占用控制在安全水位。

---

## 4. 深度系统原生生态集成 (iOS Platform Integration)

Whale 深度拥抱苹果 iOS 系统底层能力，使智能体的控制与监控无缝融入锁屏、灵动岛、桌面小组件、快捷指令、系统分享以及 APNs 推送网络。

```text
+----------------------------------------------------------------------------------------------------+
|                                     System Integration Topologies                                  |
|                                                                                                    |
|  [ Live Activities & Dynamic Island ]                                                              |
|    - Compact Leading: RunStateDot pulse | Compact Trailing: Clock timer                            |
|    - Expanded: Workspace, session title, tool summary, instant interrupt button                    |
|    - Lock Screen: SessionActivityLockCard persistent status card                                   |
|                                                                                                    |
|  [ WidgetKit Ecosystem ]                                                                           |
|    - WhaleLockWidget: Circular (count/stamp) | Rectangular (top 2 rows) | Inline (status line)     |
|    - WhaleRosterWidget: Small & Medium home screen widgets with whale://session/<id> Links         |
|    - WhaleOpenControl: ControlWidget quick switch                                                 |
|                                                                                                    |
|  [ Automation & Siri ]                                                                             |
|    - AppIntents & Shortcuts.swift: Voice queries, batch prompts injection, headless answers        |
|                                                                                                    |
|  [ Share Extension (WhaleShare) ]                                                                  |
|    - App Group draft store (images/text) -> Deep link whale://send?draft=<id>                      |
|                                                                                                    |
|  [ APNs Push Relay Architecture ]                                                                  |
|    - Go Account Service Relay -> Apple APNs HTTP/2 -> DeviceToken / RelayToken                     |
+----------------------------------------------------------------------------------------------------+
```

### 4.1 实况活动与灵动岛全状态追踪 (Live Activities & Dynamic Island)
- **基于 ActivityKit 的长周期任务监控**：通过 `SessionActivityAttributes` 与 `SessionActivityState` 精准量化后台会话的运行指标，智能体在后台执行时无需常驻前台即可全程监控。
- **灵动岛多形态自适应布局**：
  - 紧凑前置态 (Compact Leading)：展示智能体心跳呼吸点（根据执行、等待、错误状态切换光晕色彩）。
  - 紧凑后置态 (Compact Trailing)：实时显示当前步骤累计运行耗时或迭代轮次编号。
  - 极简态 (Minimal)：在多个实况活动并存时展示微缩鲸鱼图标与活动状态标记。
  - 展开态 (Expanded)：长按灵动岛展开全景视窗：
    - 顶部左侧呈现会话所属工作区图标与会话标题。
    - 顶部右侧显示已执行时间（自启动时刻以秒递增）。
    - 中部展示正在执行的工具与一行高亮摘要（如 `bash: cargo test`）。
    - 底部集成快速打断按钮，支持单手一键切断智能体后台长任务。
- **锁屏实时卡片 (SessionActivityLockCard)**：
  - 锁屏界面上常驻大尺寸交互卡片，呈现清晰的工具执行动态与阶段指示器。
  - 支持即时唤醒，点击卡片通过 DeepLink (`whale://session/<id>`) 秒级直达当前会话转录页。

### 4.2 桌面与锁屏小组件全家桶 (WidgetKit)
- **锁屏专属小组件 (WhaleLockWidget)**：
  - 圆形组件 (`accessoryCircular`)：展示当前正在运行或处于待办状态的会话总数环形图，居中呈现数量与刷新时间戳。
  - 矩形组件 (`accessoryRectangular`)：展示两条最高优先级的会话行，分别列出所属工作区、当前状态（如 `running`、`waiting`）及最近更新时间。
  - 内联组件 (`accessoryInline`)：在锁屏时间上方以单行紧凑文案提示智能体实时活跃状态。
- **主屏幕名册小组件 (WhaleRosterWidget)**：
  - 支持小号 (`systemSmall`) 与中号 (`systemMedium`) 两种规格。
  - 自动呈现最新活跃度最高的会话列表，每一行均带专属状态圆点。
  - 支持组件内直接独立点击跳转：每行通过 SwiftUI `Link` 绑定独特的 `whale://session/<id>` 路由，点击特定会话行直接进入对应对话。
- **控制中心快捷开关 (WhaleOpenControl)**：
  - 依托 ControlWidget 控制中心组件规范，使用自定义矢量 `WhaleMark` 图标。
  - 支持从控制中心快速下拉点击唤醒，一键直达当前正在运行的智能体活跃会话，或在空闲时呼出创建会话面板。

### 4.3 快捷指令与 Siri 原生集成 (App Shortcuts & AppIntents)
- **分层解耦架构 (Shortcuts.swift)**：将业务逻辑决策与界面渲染完全剥离，核心规则在 RemoteKit 内经受独立单元测试检验，AppIntents 仅负责轻量参数解析与系统接口对接。
- **Siri 智能体运行态语音播报**：用户通过唤醒 Siri 询问智能体状态，Siri 经由 AppIntent 执行轻量探测，并自动组织精炼的自然语言语音朗读当前有哪些任务正在运行。
- **自动化提示词一键投递**：支持在 iOS 快捷指令（Shortcuts）工作流中接入 Whale 动作，支持向特定会话发送固化的工程提示词（Prompt），触发智能体自动化跑批。
- **无头快速问答应答**：针对选项式或确认式的提问，用户可在快捷指令弹窗中直接完成选择并回传，无需经历应用冷启或界面跳转。

### 4.4 系统级全能分享扩展 (Share Extension / WhaleShare)
- **跨应用无缝内容投递**：在 Safari、相册、文件（Files）、社交软件等任意支持系统分享的 App 中，点击系统分享菜单即可唤出 WhaleShare。
- **沙箱隔离与草稿箱机制**：
  - 分享扩展进程不持有网络套接字、不加载长连接，亦不直连 DSH 宿主，确保系统级分享扩展的绝对稳定与极低内存占用。
  - 扩展捕获文本、网页链接或高分辨率图像后，通过 App Group 共享沙箱安全写入本地草稿存储区 (`ShareDraftStore`)。
- **深度直达与自动预填**：在分享面板中选定目标会话后，系统生成带草稿句柄的 DeepLink (`whale://send?draft=<id>`) 唤醒主 App；主 App 接收后自动在指定会话输入框预填内容并挂载已分享的附件，等待用户审阅发送。

### 4.5 APNs 远程推送通知与中继架构 (Push Notification Relay)
- **集中式安全推送中继**：自建 Go 账号服务提供高可用 APNs 中继通道（`PushRelay`），客户端通过 `PushRegistrar` 上报原生 `deviceToken`，并生成绑定 `relayToken`。
- **全场景事件推送能力**：
  - 智能体长周期任务运行完毕或异常报错通知。
  - 智能体发起 `ask_user_question` 交互提问且用户处于后台时的挂起待办通知。
  - 团队工单指派与成员 @ 提及提醒。
- **静默推送与后台预取**：支持接收后台静默推送通知，触发客户端在受限后台运行时轻量拉取会话最新增量数据，实现用户再次点开 App 时的无感秒级首屏刷新。
- **快捷通知操作 (Notification Actions)**：针对提问类通知，在系统通知横幅上下拉可直接展示快捷选项按钮，用户无需进入 App 即可完成选项决策。

---

## 5. 多形态与自适应视觉设计 (Adaptive Form Factors & Visuals)

Whale 遵循高标准的工业设计原则，构建了纯原生、通透且极具生产力特性的视觉系统，对单手人机工效、双屏折叠机姿态及大屏多列分栏进行了深度定制。

### 5.1 Liquid Glass 液态玻璃设计系统
- **单层玻璃容器设计原则**：严格执行 `One glass layer per region` 准则，控制顶栏、底部输入栏采用 iOS 原生液态毛玻璃材质 (`.dsGlass`)，转录内容卡片则采用实底中性色内容轨道，坚决杜绝多层毛玻璃嵌套引发的视觉浑浊与 GPU 过度混合。
- **DeepSeek 官方品牌色彩矩阵**：
  - 核心基调色：以 DeepSeek 品牌蓝 (`#6FA5E0` / `dsBlue`) 为主视觉基石，延伸出浅色与深色模式下的平衡高对比阶梯。
  - 严苛的 WCAG AA 无障碍认证：正文、标题与关键文本色彩在两套外观下均达到并超越 4.5:1 的色彩对比度规范；所有功能图标与状态指示点均达到 3:1 以上标准，兼具设计感与可读性。
- **Iconoir 原生矢量字形集成 (DSGlyph)**：自研封装 Iconoir 矢量图标库，通过 `DSGlyph` 组件以纯原生方式绘制，彻底取代位图资源，在不同分辨率与字号缩线下保持绝对清晰、线条权重恒定。
- **高性能富文本与代码高亮排版 (DSMarkdown)**：
  - 专为流式渲染优化的高性能 Markdown 解析器。
  - 针对代码块内建高亮着色、语言类型识别与一键全选复制。
  - 原生支持复杂 Markdown 表格横向顺滑滚动浏览，多级嵌套无序/有序列表自适应缩进对齐。

### 5.2 iPhone 17 (402pt) 极致单手人机工效
- **402pt 基础网格基准**：严格基于主流旗舰物理设备的 402pt 宽度基准网格进行间距与组件尺寸微调，确保所有卡片内边距、行间距与外边距黄金比例贴合。
- **单手操作拇指舒适热区**：将高频操作（发送、打断、模型选择、权限切换、工具折叠展开）严格收拢在屏幕底部 1/3 区域，单手大拇指可自然触达，无须伸展换手。
- **零跳动软键盘动力学避让**：精准监听系统软键盘升起与落下动画曲线，动态同步调整转录列表底部填充与输入框位移，消弭键盘弹出时视口闪烁或内容跳跃问题。

### 5.3 iPhone Duo 双屏折叠多姿态深度自适应
- **动态宽度档位判定器 (AdaptiveLayout)**：
  - `compact`：宽 < 600pt，对应常规直板手机或折叠屏外屏。
  - `regular`：宽 600pt - 899pt，对应折叠屏内屏竖屏展开态或分屏态。
  - `wide`：宽 >= 900pt，对应折叠屏内屏全展开横屏态或大屏设备。
- **双硬件显示端口原生适配**：支持针对 iPhone Duo 内屏（展开态 2853×2007）与外屏（折叠态 1398×2034）的双硬件显示端口进行像素级布局调度。
- **三重物理姿态智能重构**：
  - 闭合姿态 (Closed)：在外屏以紧凑 `compact` 模式高效单手运行。
  - 半折叠立式悬停姿态 (Partially Open)：上屏自动锚定为转录会话流或工具执行预览监视器，下屏自动流转为控制台与键盘输入区，化身桌面级微型终端。
  - 全展开平铺姿态 (Open)：内屏大视野展开，自动重组为多列并行布局，左侧常驻会话与任务看板列表，右侧主视口实时推进对话流。
- **舒适阅读宽度约束 (readableMeasure)**：在大屏展开模式下，正文阅读轨道宽度被硬性约束在舒适的 640pt，避免过长文本行导致的换行阅读困难，两翼留白区域智能容纳工具面板与任务辅助视图。

### 5.4 iPadOS 与多列分栏架构 (NavigationSplitView)
- **原生三栏自适应分割视图**：在大屏 iPadOS 环境下自动激活三栏架构：
  - 主导航侧栏 (Sidebar)：集成会话、任务看板、小队编排与团队协作频道的全局入口。
  - 内容导航栏 (Content)：呈现当前选定维度的详尽列表（如会话名册、小队成员清单或任务看板列）。
  - 主视口详情栏 (Detail)：全屏呈现会话交互转录、卡片交互或任务执行细节。
- **分栏拖拽与折叠自由度**：支持根据用户注意力按需折叠前序侧边栏，提供沉浸式全屏对话或大视口多智能体实时监视体验。

---

## 6. 账号、加密与云端同步 (Account, Security & Sync)

Whale 确立了业界领先的数据安全与隐私保护标杆，构建了多源免密身份接入、硬件级端到端加密云配对，以及双向自愈的 StoreKit 2 商业化权益体系。

```text
+----------------------------------------------------------------------------------------------------+
|                                    Cloud Pairing Vault Security                                    |
|                                                                                                    |
|  Device A (Whale iOS)                                                                              |
|    |                                                                                               |
|    |-- 1. Pack Host Origin + Token + DeviceID                                                      |
|    |-- 2. Generate 256-bit Key -> Save to iCloud Keychain (kSecAttrSynchronizable = true)          |
|    |-- 3. AES-GCM Encrypt -> Output Ciphertext + Nonce + KeyID                                     |
|    |                                                                                               |
|    v                                                                                               |
|  Account Service (Go on Linux VPS) [Zero-Knowledge]                                               |
|    - Stores KeyID, Nonce, Ciphertext only                                                          |
|    - Cannot decrypt anything: holds NO key and NO plaintext credentials                           |
|                                                                                                    |
|  Device B (New iPhone / iPad)                                                                      |
|    ^                                                                                               |
|    |-- 4. Syncs Key from iCloud Keychain via Apple E2EE Cloud Hardware Enclave                     |
|    |-- 5. Downloads Ciphertext + Nonce from Account Service                                        |
|    |-- 6. Decrypts locally -> Instantly connects to DSH Host without manual pairing                |
+----------------------------------------------------------------------------------------------------+
```

### 6.1 多源无缝身份认证体系
- **Sign in with Apple 原生认证**：深度集成苹果官方登录体系，利用安全硬件生成并校验 `identityToken`，服务端通过 Apple 公钥证书 (JWKS) 实施严格的 RS256 签名校验，保护用户隐私。
- **GitHub OAuth 2.0 开发者接入**：针对专业开发者提供 GitHub OAuth 网页授权接入流程，服务端按序调用令牌兑换、公开资料读取与验证邮箱获取端点，完成开发者身份确认。
- **多身份统一聚合与解绑**：账号体系支持单一用户账户同时关联绑定 Apple ID 与 GitHub 身份，便于跨设备多途径免密登录。
- **无状态高安全会话管理**：客户端存储基于 SHA-256 哈希的安全会话凭据，支持服务端毫秒级主动撤销以及具备访问自动滑动续期的保活机制。

### 6.2 零知识端到端加密云配对保险库 (Cloud Pairing Vault)
- **全链路云配对难题突破**：解决用户在多台 iOS 设备或更换新机时，需要手动重新扫码或反复输入 DSH 宿主配对 Token 的痛点，实现开箱即用的跨端配对同步。
- **AES-GCM-256 高强度端到端认证加密**：
  - 宿主 WebSocket 地址 (`origin`)、设备长期凭据 (`deviceToken`) 及宿主设备标识 (`deviceID`) 均在客户端本地进行打包。
  - 使用本地生成的 256 位对称密钥与高熵随机数 (`nonce`) 进行 AES-GCM 强加密。
- **硬件托管与 iCloud Keychain 跨端同步**：
  - 主对称密钥 (`vaultKey`) 仅保存在客户端本地内存与 Apple iCloud Keychain 中，标记 `kSecAttrSynchronizable = true`。
  - 密钥借助苹果端到端硬件安全信道在用户本人受信任的 Apple 设备间无缝安全同步。
- **真正的服务端零知识 (Zero-Knowledge)**：
  - 自建 Go 账号服务仅存储不透明的密文包 (`ciphertext`)、随机数 (`nonce`) 与密钥编号 (`keyID`)。
  - 账号服务端无密钥、无明文，即便云端数据库被完全物理拖库，攻击者也绝对无法解密用户的 DSH 宿主地址与访问凭据。
- **新设备无感恢复 (Vault Adoption)**：在新手机上首次登录 Apple ID 并打开 Whale，客户端自动从 iCloud Keychain 提取私钥，向云端拉取保险库密文并完成原地解密，瞬时与宿主建立安全连接。

### 6.3 权威双向订阅账单与权益治理体系 (StoreKit 2 & App Store Server API)
- **纯原生 StoreKit 2 架构**：客户端基于 Swift 6 严格并发模型实现 `StoreKitGateway` 与 `BillingStore`，直接与 iOS 系统 StoreKit 2 通信，无需接入任何第三方闭源支付 SDK。
- **阶梯式商业权益矩阵**：
  - `Free`（免费版）：单宿主本地直连、基础会话流、单代理调度。
  - `Plus`（高级订阅）：启用端到端云配对保险库同步、APNs 集中式推送中继、长周期任务后台唤醒。
  - `Pro`（专业订阅）：解锁多代理小队全自动化协同、无限制任务看板周期调度、团队协同中心完整权限。
- **App Store Server API 2.0 异步权威对账**：
  - Go 服务端作为权威账单决策方，独立接入苹果 App Store Server API 2.0 异步通知接收通道 (`appstore_events`)。
  - 毫秒级处理用户续费、取消续订、宽限期进入、跨档位升降级以及退款撤回事件，确保账本状态与苹果官方实时对齐。
- **多重权益自愈兜底机制**：
  - 客户端每次向账号服务发起 `/v1/me` 请求时，服务端自动比对本地账本与苹果订阅状态，实现订阅权益的主动静默自愈。
  - 遇到网络异常或断网时，客户端支持基于 StoreKit 2 本地加密凭证 (`Transaction.currentEntitlements`) 离线降级保障基础使用体验，待网络恢复后平滑完成在线双向对账。

---

## 7. 多主机切换 (Multi-Host Switching)

Whale 具备在单台 iOS 设备上管理、切换多台 DSH 宿主工作站的能力，并建立端到端加密的多主机配对云端同步机制。本节记录数据面、服务面与状态机；界面入口是会话页的宿主标识（`HostChip`）与切换面板（`HostSwitcherSheet`）。

### 7.1 本地主机账本 (HostLedger & PairedHost)
- **多主机本地数据模型 (PairedHost)**：定义 9 个标量字段的宿主状态持久化结构：`id`（本地唯一标识，配对时生成）、`alias`（显示别名，重名自动追加数字消歧）、`origin`（裸 ws/wss 地址）、`relayOrigin`（可选中继会合点）、`deviceID`（宿主授予的设备标识）、`pairedAt`（配对时刻）、`lastUsedAt`（最后切换或使用时刻，用作排序主键）、`lastSessionID`（最后停留的会话 ID，用于切换直达 landing）、`vaultHostID`（关联的云端 vault 记录标识）。
- **无状态直读直写账本 (HostLedger)**：值类型结构，内部不保留任何易产生过期的内存缓存状态，每次操作均直接编解码底层持久化存储，保障前后台与各线程视角的强一致性：
  - 5 个只读查询接口：`hosts`（按 `lastUsedAt` 倒序、同秒按 `id` 排序返回全部已配对主机）、`activeID`（当前活跃主机标识）、`active`（当前活跃主机实体）、`host(id:)`（按标识检索主机）、`token(for:)`（从 Keychain 中读取当前主机的设备令牌）。
  - 5 个状态变更动作：`add(_:token:)`（原子记录凭据、主机行并切换至新主机）、`setActive(_:)`（更新使用时刻并置为活跃）、`rename(_:to:)`（重命名别名并自动消歧）、`forget(_:)`（删除 Keychain 凭据、主机行并自动平滑切换至剩余主机中最近使用的一台）、`recordLanding(sessionID:for:)`（记录该主机的最后浏览会话）。

### 7.2 按主机凭据隔离与缓存分流
- **Keychain 凭据隔离 (HostCredentialVault)**：彻底摆脱单主机时代固定 Keychain 账户（`device-token`、`device-id`）导致的混淆风险。`HostCredentialVault` 将设备令牌与设备标识隔离存储在 `device-token.<hostID>` 与 `device-id.<hostID>` 两个独立账户中，每次切换主机重新绑定对应账户，确保向宿主发起的连接绝不串用其他机器的凭据。
- **按主机启动缓存分流 (LaunchCache forHost)**：会话名册快照（`roster.json`）与看板快照（`board.json`）按主机隔离保存在 `Whale/cache/<hostID>` 子目录下。切换主机时自动切换缓存目录，离线或弱网启动时展示对应主机的独立离线视图。

### 7.3 端到端加密多主机 Vault 同步
- **复合主键与独立存储**：Go 服务端 `pairing_vaults` 表采用 `(user_id, host_id)` 联合主键，一台宿主一行独立密文，彻底解决旧版单条记录后写覆盖丢失其他机器的问题。
- **集合路由契约**：服务端暴露 `POST /v1/pairing/vaults`（按账号+hostId 写入密文）、`GET /v1/pairing/vaults`（倒序列出全部主机密文）、`DELETE /v1/pairing/vaults/{hostId}`（幂等删除主机密文）。
- **统一主密钥与逐条独立鉴权**：客户端使用一把 iCloud Keychain 同步的 32 字节对称密钥（AES-GCM-256）管理全部主机记录；每条记录携带 4 字节的 `keyId`。在解密多条记录时，逐条验证 `keyId`。
- **逐条容错拉取 (restoreAll)**：`PairingVault.restoreAll()` 与 `restoreReport()` 在解密多条云端记录时具备独立容错机制，单条记录损坏或密钥不匹配（`.keyMismatch`）直接跳过并在故障列表中点名，不拖垮账号下其余有效主机的恢复。

### 7.4 档位配额规则与策略边界
- **客户端本地配额 (HostQuota)**：`free` 档位在客户端限制最多配对 1 台主机；`plus` 与 `pro` 档位不设主机数量上限。配额仅在配对入口拦截，超出时提示升级。
- **配额解耦与降级保护**：配额判定独立于 `HostLedger` 账本之外。订阅过期降级为 `free` 时，本地已配对的多台主机绝不被删除或隐藏，用户依然可在已配对主机间自由切换。
- **服务端不设档位闸门**：服务端在 `pairing_vaults` 端点上不设订阅档位拦截，`free` 账号同样可存至多 16 条主机记录。理由：多主机本地切换能力在客户端可被绕过，服务端只能挡住跨机同步这一项云端价值；为半个门给所有 free 用户的写入操作引入 403 风险得不偿失。
- **16 条容量上限与旧槽位**：每账号至多存储 16 条主机密文（防写放大）。老客户端使用的空串旧槽位（`hostId = ""`）同样占用 16 条上限中的一格，达 16 条后新写入均回 409 `vault_limit`，不做豁免。

### 7.5 旧单条 Build 的迁移与向前兼容
- **本地凭据与状态迁移**：首次运行多主机版本时，`HostLedger.adoptLegacyPairing()` 自动检测旧版固定 Keychain 凭据（`device-token`、`device-id`）与 `WhaleOrigin`，将其平滑迁移为第一台具名主机并设为活跃。旧 Keychain 账户采用复制机制保留不删，老版本客户端并行启动依然可用。
- **旧缓存无缝接管**：`LaunchCache.forHost` 首次被主机调用时，自动将 `Whale/cache` 根目录下的历史缓存文件移动至首个主机的独立子目录中，并写入 `.legacy-adopted` 标记，避免用户升级后离线数据丢失。
- **服务端旧端点兼容**：服务端原 `POST /v1/pairing/vault` 与 `GET /v1/pairing/vault` 保持一字未改，语义等价于 `host_id = ""` 的特殊槽位；旧数据库数据已在 0006 迁移中回填至该槽位，未升级的老客户端无感平滑运行。
- **明文解码兼容**：客户端 `VaultPayload` 解码时若缺失 `hostId`，自动缺省解为空串 `""`，旧版数据被视作合法配对正常解析。

### 7.6 独立握手通道与跨机采纳
- **独立 WebSocket 握手 (AppModel.pairHost)**：配对握手跑在专用的独立长连接与内存变量 `PairingHandshakeVault` 上，握手成功前不落盘、不污染当前活跃会话与 Keychain；配额在握手前后双重把关；全树仅 `HostLedger.add` 一处最终落盘写入凭据。
- **跨机主机采纳 (VaultAdoption.missing)**：换机或登录后，调用 `restoreAll()` 拉取云端全部主机，通过 `VaultAdoption.missing` 仅补齐本地尚未持有的主机；本地已有的主机绝不被云端覆盖，保持本地最新凭据权威。

### 7.7 跨机前台聚合、aid 推送闭环与设备吊销（minor 23 追加）

- **活跃主连接 + 非活跃副连接池**：当前活跃宿主只由主 `SessionStore` 连接；其余已配对宿主由池各维持至多一条副连接，读取 `session.list`/`approval.list`/`question.list`/`jobs.list`/`host.readiness` 并归并跨设备审批、提问、运行与失败待办，不建第二套主 Store。
- **iOS 切机零目标断开**：iOS 先拨通旧活跃宿主池连接（≤6 s 预算）再停旧主连接，并把目标宿主的 live 池 socket 直接移交新主 `SessionStore` 复用。Android 为保持同宿主单 socket 则先退役目标副连接再建新主连接，存在短暂 `pairedClients=0` 审批撤回窗口（未在真机验证，详见 §9.4 与协议 §42.7）。
- **`hostId` 深链与精确审批**：内部深链与本地横幅落地 URL 为 `whale://session/<id>?aid=<aid>&hostId=<localId>`（或 `hostTag`），桥原始 `url` 不变。`HostLedger` 持久化唯一 `hostTag ↔ hostId` 映射，歧义 tag 拒绝盲选。
- **推送按钮严格对账**：审批按钮必须有确切 `approvalId`/`aid`，在目标宿主的持久连接上先 `approval.list` 对账 `(id, sessionId)` 再单次 `approval.resolve`；缺 aid、矛盾或超时绝不回退最新审批或盲重发。提问按钮先 `question.list` 核对选项；未知 question 分类只导航。
- **按宿主推送偏好与设备管理**：支持向每台已配对宿主同步 `push.register` 与 `push.prefs`（350 ms 防抖）；长跑前 `host.readiness` 预检（旧桥降级提示）；「Forget on this phone only」纯本地清理与「Revoke on host」远端单次吊销彻底分开。

---

## 8. 功能特性矩阵与系统能力对照表

为方便工程实现、验收审查与回归测试，下表汇总呈现 Whale 核心功能特性的技术规格与归属分层：

| 模块大类 | 功能特性项 | 核心代码与协议载荷 | 运行表现与关键约束 |
|---|---|---|---|
| 会话流 | 流式 Token 渲染 | `ProtocolV1.Topic.sessionDelta` | 逐 token 增量刷新，StreamCadence 120Hz 律动缓冲 |
| 会话流 | 思考链折叠区 | `DeltaKind.reasoning` | 首 token 即刻折叠，展开支持流光与全屏阅读 |
| 会话流 | 结构化工具卡片 | `ToolCard`, `ToolKind`, `ToolPresenters` | 17 种工具家族映射，Diff/Grep 高亮，RunStateDot |
| 会话流 | 原生提问卡片 | `QuestionCard`, `questions.v1` | 单选/多选/自定义输入，键盘防遮挡，结算防重 |
| 会话流 | 动态模型切换 | `ComposerControls`, `ModelChipData` | 44pt 控制栏，provider/model/effort 无缝切换 |
| 会话流 | 打断与触底跟随 | `SessionRun`, `ScrollFollow` | 毫秒级打断，上滑智能挂起，新输入自动恢复吸底 |
| 会话流 | 深度历史回溯 | `session.history.deep` | 顶部上拉按 50 轮分批请求，seq 区间去重对齐 |
| 会话流 | 话题分支衍生 | `session.fork`, `TopicThreadLedger` | 任意消息节点切断衍生独立 Session，不污染主会话 |
| 多代理 | 子代理嵌套线程 | `SubagentThread`, `WorkCardRow` | Slack 风格父子会话折叠，独立下钻沉浸式详情页 |
| 多代理 | 任务看板 | `TaskBoardView`, `BoardStore` | 5 列状态，乐观更新，once/cron 计划任务，父子树 |
| 多代理 | 验收门禁重置 | `reset-verification`, `BoardAction` | 清除环境异常标志，支持外部结果回填 |
| 多代理 | 智能体小队 | `SquadsStore`, `SquadDetailView` | 领队预设编排，成员专属提示词，一键全队协同 |
| 多代理 | 成员独立派发 | `MemberRunSheet`, `squadsRunMember` | 选定单一组员注入首条指令，启动独立排期会话 |
| 多代理 | 团队协同中心 | `TeamHubStore`, `TeamInboxView` | 团队频道，@提及句柄，工单与看板镜像双向联动 |
| 微前端 | ui.present 嵌入 | `ui.v1`, `UISurfaceCard`, `UISurfaceView` | 智能体动态下发 HTML 卡片，严格 256 KiB 上限 |
| 微前端 | 双向交互闭环 | `webkit.messageHandlers.dshui` | postMessage 8 KiB 载荷，转为 ui.event 结算工具调用 |
| 微前端 | 内存防爆机制 | `UISurfacePool` | 严格限制最多 3 个活跃 WebView 进程，视口离开释放 |
| 原生集成 | 实况活动与灵动岛 | `SessionActivityAttributes`, `ActivityKit` | Compact/Minimal/Expanded 态自适应，打断按钮 |
| 原生集成 | 锁屏小组件 | `WhaleLockWidget` | accessoryCircular, accessoryRectangular, accessoryInline |
| 原生集成 | 桌面名册组件 | `WhaleRosterWidget` | systemSmall / Medium，独立深链 whale://session/<id> |
| 原生集成 | 控制中心快捷键 | `WhaleOpenControl`, 控制中心 ControlWidget | 矢量 WhaleMark 图标，单手下拉一键唤醒活跃会话 |
| 原生集成 | 快捷指令与 Siri | `Shortcuts.swift`, `AppIntents` | 自然语言播报运行态，自动化发送 Prompt，快捷答题 |
| 原生集成 | 系统分享扩展 | `WhaleShare`, `ShareDraftStore` | Safari/相册跨 App 分享，App Group 暂存，草稿预填 |
| 原生集成 | APNs 推送中继 | `PushRelay`, `PushRegistrar` | 集中式自建中继，长任务完结提醒，提问快捷操作 |
| 视觉设计 | Liquid Glass | `DesignSystem.swift`, `.dsGlass` | 严格单层玻璃，纯色实底轨道，WCAG AA 4.5:1 对比度 |
| 视觉设计 | 矢量字形系统 | `DSGlyph`, Iconoir | 纯原生矢量渲染，全字号无损缩放 |
| 视觉设计 | 流式排版高亮 | `DSMarkdown` | 流式代码语法着色，等宽数字，可横向滑动表格 |
| 视觉设计 | 单手人机工效 | 402pt 基础网格 | 底部 1/3 单手操作热区，零跳动软键盘动力学避让 |
| 视觉设计 | 折叠屏多姿态 | `AdaptiveLayout`, iPhone Duo | Closed / Partially Open / Open 姿态，640pt 阅读宽度约束 |
| 视觉设计 | iPadOS 多列分栏 | `NavigationSplitView` | 侧边栏/内容列表/主详情三栏解耦 |
| 账号安全 | 多源身份认证 | `AccountAPI`, Apple ID / GitHub OAuth | RS256 JWKS 验签，OAuth 兑换，无状态 SHA-256 会话 |
| 账号安全 | 零知识云配对 | `PairingVault`, AES-GCM-256 | 主密钥存储在 iCloud Keychain，服务端零知识存储密文 |
| 多主机 | 本地主机账本与凭据隔离 | `HostLedger`, `HostCredentialVault` | 9 字段 PairedHost，Keychain device-token.<id> 隔离，无状态直读直写 |
| 多主机 | 多主机 Vault 同步与容错 | `PairingVault`, `/v1/pairing/vaults` | (user_id, host_id) 联合主键，16 条上限，逐条 keyId 与容错恢复，旧槽位兼容 |
| 会话运维 | Job 输出游标跟随与单次停止 | `jobs.output`, `jobs.kill`, `OpsTransport` | 字节偏移拼接去重、UTF-8 切口保护；kill 单次不盲重试 |
| 会话运维 | 定时任务 CRUD 与 CAS | `schedule.*`, `schedule.changed` | `expectedUpdatedAt` 冲突对照与显式重应用；默认 web profile 未装 schedule 时降级 |
| 会话运维 | 只读工作区文件浏览器 | `files.list/read/stat/readBytes/search` | 文本版本/行号连续校验，二进制回退 hex；版本变化拒绝混拼 |
| 会话运维 | 双向交互终端 | `terminal.v1`, `terminal.frame`, ANSI ScreenBuffer | 宿主 `gateway.stream` 全双工；detach 保进程、close 杀进程；重连新快照零重放 |
| 会话运维 | 队列/全局搜索/`@` 引用/文件回执 | `queue.v1`, `queue.edit.v1`, `search.v1`, `prompt.file.v1` | 能力门控降级；文件 ≤6 MiB base64、≤16 回执；子代理拒文件回执 |
| 多宿主 | 跨机待办与精确 aid 通知 | `approval.list`, `push.prefs.v1`, `devices.revoke` | 缺 aid 失败关闭；本地 Forget 与远端 Revoke 分离；Android 切机撤回窗口待真机验证 |
| 商业订阅 | StoreKit 2 计费 | `BillingStore`, `StoreKitGateway` | Free / Plus / Pro 阶梯权益，无外部支付 SDK |
| 商业订阅 | 权威异步对账 | `appstore_events`, App Store Server API | 服务端异步通知核销，/v1/me 主动静默自愈 |

---

## 9. 移动 Agent 运维台与会话核心增强（minor 23）

本节对应协议 v1 [§42–§44](protocol-v1.md)。全部功能经 `hello.cap` 与 `hello.r.capabilities` 双向能力名门控：桥未公告对应能力时客户端零 RPC 或收起入口；运行期收到 `unknown-method` 或对应 `*-unavailable` 后只把该域标为不可用并停止重试。`PROTO=1`、路径 `/ios/v1` 与旧方法行为不变。

### 9.1 会话内运维工具（iOS 与 Android）

- **Job 输出与停止**：`jobs.output` 按字节偏移 `from`/`next` 拉取，客户端拼接 `chunks` 时跳过重叠区间，跨多字节 UTF-8 切口跳到完整字符边界并维护单调游标与 `lossy`/缺口提示；`jobs.kill` 必须携带 `sessionId` 且确认后只发一次。宿主 `jobs.list`/`jobs.output`/`jobs.kill` 不可用时只降级 Job 控制，不影响其它面板。
- **定时任务（Schedule）**：覆盖 `deliveryLimits`/`catalog`/`list`/`view`/`history`/`create`/`edit`/`run`/`deleteInactive` 九个宿主方法；输入使用宿主 snake_case timing、回放 camelCase 记录。更新/删除/暂停恢复带 `expectedUpdatedAt` CAS；同时识别 RPC 错误码与成功正文里的 `schedule_conflict`，冲突后先 `schedule.view` 拉取宿主最新版供对照，用户点击「Reapply mine / 基于最新版本重新应用」才用新 `updatedAt` 提交一次。`schedule.changed` 100 ms 桥合并、客户端防抖静默刷新；`schedule.deliveryLimits` 与 `schedule.deleteInactive` 严格发空载荷 `{}`。
- **只读工作区文件**：只调 `files.list/stat/read/readBytes/search` 只读方法。文本预览按 1-based 行窗口拼接并核对 `version` 与连续行号，版本变化或跳号即停止拼接提示重载；`workspace-file/not-text` 回退 `files.readBytes` 生成有界十六进制预览；搜索/目录截断给出提示。文件正文只驻留内存，不写 Room 或本地文件缓存。
- **交互终端**：客户端用纯自研 ANSI 屏幕缓冲（支持跨帧拆开的 CSI/OSC、resize、光标与擦除）把宿主 `snapshot.screen` 与后续 `output.data` 画到同一字符网格，按 `sequence <= lastSequence` 去重。`terminal.attach` await **之前**先登记附件槽位与代次号，避免先到的 `snapshot` 帧丢失。客户端可选单调递增 `sequence` 供桥去重并以 `ack.clientSequence` 回显；`detach`/断链只清附件与未确认输入、不重发字节，`close`（需二次确认）才杀进程，`handBack` 把输入控制权交还代理并提示非 shell 前台程序的敏感输出风险。
- **宿主级 Settings 入口**：iOS「Settings → Agent & host operations / Diagnostics & readiness / Paired devices」与 Android「Settings → Agent operations」提供跨会话 Job、定时任务、文件、终端选择器，以及链路诊断（`diagnostics.link`）、宿主各域就绪度（`host.readiness`）、只读插件清单（`plugins.list`）与设备吊销。

### 9.2 输入框、队列、搜索与多会话草稿

- **`@` 文件路径引用**：`session.fileReferences` 按光标 token（支持引号路径、`@` 后的普通/邮箱排除规则与 UTF-16 偏移）拉取宿主候选，下钻目录后把绝对路径格式化为 mention 插入草稿；路径无法编码为 mention 时给出提示。
- **文件附件与回执**：非图像文件先经 `session.fileStage` 暂存为 `receiptId`，`session.prompt` 用 `files`/`{type:"file", receiptId}` 发送（≤16 个、base64 ≤6 MiB），纯文件提示可不带文本；子代理会话禁发文件回执并在上传前本地拦截。图像仍走原有图像附件通道。`user-message` 增量的 `files` 与原始快照 entry 文件块都会恢复成可见附件行。
- **宿主消息队列面板**：`queue.v1` 读取当前会话收件箱队列，`queue.edit.v1` 支持编辑（非空白且 UTF-8 ≤64 KiB）、移除、`steer` 与 `resumeQueue`；接口回 `unknown-method` 或 `queue-unavailable` 时收起面板入口且不再反复请求。
- **全局会话搜索**：`search.global` 支持过滤是否包含/仅已归档（`exclude`/`include`/`only`）、分页游标与索引未启用提示（`available:false` 不是报错）；结果点击打开对应会话。
- **草稿隔离与新线程开关**：草稿按 `(hostId, sessionId)` 隔离持久化并做最旧淘汰；支持「在新线程发送」切换，切到新线程的首条消息不带附件。子代理收尾消息默认折叠成一行（`Collapses/Expands` 无障碍提示已补中文化），点击可展开完整收尾内容。

### 9.3 任务看板模型、并发写与失败可见性

- 模型目录优先读顶层非空 `catalog`、回退 `verification.catalog`，目录缺席视为暂不可得而非空白名单；新建卡片也可选模型与推理强度（不选模型不能单独钉 effort）。
- 只改模型时 patch 只带 `model: "<provider>/<model>"` 省略 `reasoningEffort`，不再误清已存档位；显式清除档位传 `""`/`null`。
- 显式钉住的模型被 `selectModel` 拒绝时，宿主在执行前终止 launch、零 Prompt 入队，并把 execution 结算为 `failed` 且写入 `errorCode: "model-selection-failed"` 与可读 `error`；手机端通过 `board.changed`/`board.snapshot` 看到失败卡片与原因，不再静默拿默认模型跑任务。未钉模型的卡片仍允许走宿主默认回退。
- iOS `BoardStore` 用 FIFO 队列串行执行写操作不再吞掉连点；Android 回滚按快照实例同一性保护并发宿主读，并保留 apply 应答未携带的 `adoptedToken` 避免增量退化。

### 9.4 当前验证与未验证边界

- 已在本机（Windows）验证：dsh-web 桥与两个看板包的类型检查及 Vitest 全量通过；Whale Android JVM 单测与 `assembleDebug` 通过；iOS `Localizable.strings` 静态语法、键唯一性、UTF-8 排序与占位符一致性脚本校验通过。
- **未验证**：iOS Swift/Xcode 编译与全部 `RemoteKitTests`（含新增测试文件）在当前 Windows 环境未运行；物理 iPhone 17 与 Android 真机未验收；真实宿主上的 PTY 双向终端、真实 APNs/FCM 密钥投递、真实 schedule 触发、默认 web profile 的 schedule 域（未挂载属预期降级）均未实测。Android 切机 `pairedClients=0` 审批撤回窗口未做真机实测；桥与 `Server/go` 的推送元数据白名单透传代码已交付，但公网账号服务部署版本与经中继的真实 APNs/FCM 端到端投递未实测。
