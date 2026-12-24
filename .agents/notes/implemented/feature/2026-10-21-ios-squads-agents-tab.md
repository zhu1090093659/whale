# Agent Note: Agents 页改用宿主的小队模型（squads.v1）

Status: implemented

## Problem

手机上的 Agents 页一直在读任务看板：一个成员是带 `agent` 标签的卡，一个部门是卡上的 `dept:<name>` 标签（`AgentDirectory` 折出来，`AgentDirectoryView` 画出来）。这套推导成立的前提是"人会被建造成卡"，而卡是**工作**的载体，不是人。用户已经要求退役这个设计：五张 agent 卡归档之后，同一块板的其余卡没有一张带 `agent` 标签，于是这一页显示 "No agents on this board"——一个既没说清为什么空、也指不出下一步的空状态。

宿主侧同期交付了真实的**小队**模型：[protocol-v1.md](../../../../docs/protocol-v1.md) §27 追加 `squads.v1` 与五个方法（`squads.state` / `squads.list` / `squads.runs` / `squads.runMember` / `squads.runSquad`），小队与其成员由 `dsh-agents` 插件定义、由桥服务。桌面端已经发版。手机这一半要么按 §27 写，要么这一页就只剩一句"板上没有人"。

## Decision

- **协议层照 §27 逐字落地**：`Squads.swift` 里是五个方法的 `SquadsTransport`、`BridgeClient` 的五个默认实现、两份请求体（`SquadsRequest.runMember` / `runSquad`）与四种应答体（`Squad` / `SquadMember` / `SquadRun` / `SquadsState`）。能力名 `squads.v1` 追加在 `clientCapabilities` 末尾（§27.2），早先的名字一个位置都不动；`minor` 仍是客户端自己的 1，§27.6 把它提到 15 的是**回复**的号。
- **能力门是两道，不是一个开关**：客户端在 `hello.cap` 里声明它（不声明则五个方法一律 `unknown-method`），宿主在 `hello.r.capabilities` 里公告它（不公告说明那台 Mac 的桥还没有这条通道）。`SquadsStore` 从 `SessionStore.hostCapabilities` 现取，缺名字时**一个帧都不发**，只把 `availability` 落到 `unavailable("squads.v1")`。
- **四种"没有行"的原因各说各的**：能力未公告、能力公告但宿主够不到小队域（`squads-unavailable`，§27.6）、链路没到（未连接／未配对）、宿主答了但没有小队。前两种都不是"这台宿主没有小队"，画成空列表就是把两句话并成一句，所以这一页现在有四个不同的空状态、四个不同的标识符。
- **读一次拿两半**：页面只调 `squads.state`（定义 + 运行 + `presets?` + `host.ownerPid?`），因为 §27.3 让名册与运行史是同一次读取的两半，分开读就可能互相矛盾。`presets` 缺席照 §27.3 读成"没有可读的预设注册表"，不是空列表。
- **两条运行指令各带一样的可选文本，但语义不同**：`runMember` 的 `firstMessage?` 是排给会话的第一条用户输入，`runSquad` 的 `goal?` 是 Lead 会话 system prompt 里的 `team:squad` 上下文、**不**走第一条消息（§27.3）。两份请求体都由纯函数生成，空白文本一律不发（发一个空串是让宿主排一条空输入，或往 Lead 的提示里写一个空目标）。
- **写完自己重读**：§27.7 不推送事件，所以两条运行指令成功后立刻重读 `squads.runs`；返回的那条 run **先**折进本地列表再重读，重读失败也不会让"刚启动的运行"从屏幕上消失。
- **错误码原样过线**：`unknown-method` 与 `squads-unavailable` 收进 `availability`（事实，不是失败）；`squads-run-unavailable` 与插件自己的码（`team-not-found` 等）作为 `SquadRunOutcome.refused(BridgeFailure)` 原样呈现——桥上没有第二张码表，这一侧也不发明一张。
- **界面对齐既有语言**：Agents 页是 小队列表 → 小队详情（成员 + 运行 + 运行历史）。小队行是名字、成员数、描述；详情页的成员卡是名字、preset / permission / model / reasoningEffort（只印宿主说了的）与折叠的 brief，主操作是 `Run squad`（可填 goal），每个成员一个 `Run member`（可填第一条消息，在 sheet 里）。标签栏仍是 Agents，`root-title-agents` 标识符不变，所以既有的对齐与分隔符 UI 用例不用改。
- **退役的范围只到 Agents 面**：删掉 `AgentDirectoryView.swift`、`AgentThreadView.swift`、`MemberDetailView.swift`、`AssignWorkSheet.swift`、`AgentDirectory.swift` 与两份只服务它们的测试（`AgentDirectoryTests` / `MemberDeletionTests`），以及 `BoardRules` 里只被成员页调用的 `MemberDeletion` 一段。Tasks 页、看板写入、`board.*` 一个都没动；`agents.v1` 原样留着，`session.create` 的预设选择仍走 `CreateSessionSheet`。
- 取代关系：`AgentDirectory` 那套"卡即成员"的推导与 [Agents 页删掉宿主状态卡](../simplification/2026-10-18-agents-host-card-removed.md) 记录里保留的 `boardPhase` 读法一起消失——**那条记录本身不改**，它记录的是当时为什么留；留下它的那份读法如今没有调用者，因此随文件一起删除。

## Alternatives considered

- **把看板推导留着，另开一个小队页**：两套"人"的模型会在同一个标签栏里并存，一张卡和一个成员定义说的是不同的事，用户已经明确退役前者。留下它只会让"为什么这里有两个 Agents"变成下一次要回答的问题。
- **把小队从看板卡推导出来**（卡上写 squad id）：这正是被退役的设计换个字段。§27.1 说定义与运行都属于 `dsh-agents`，桥不复制这个模型，也不复用任务看板卡。
- **能力缺席时把入口隐藏**（§27.6 的原话是"隐藏小队入口，退回它原来的 agent 来源"）：原来那个来源就是要退役的东西，退回去等于让这一页在未重启的宿主上什么都不说。用户给的验收标准要的是"明确的一句话，而不是空列表"，所以这里画的是句子，不是隐藏。
- **加一个 DEBUG 小队 fixture 来证明列表能画**（`JobsFixture` 的先例）：那会证明的是 fixture 能画，不是宿主在服务；这一轮的验收要的是**线上**那张图。真机上的能力缺席状态已经截到了（见下），列表本身留给宿主重启后由用户或下一轮会话取图。
- **运行成功后跳到会话页**：跳转把一个"开了一个会话"的动作变成"离开小队页"，而 §27.7 刚要求在同一页看到运行历史。返回的 run（session id / kind / status）就画在操作下面，会话从名册打开——那是 id 的既有入口。
- **给小队加一个推送主题**：§27.7 明确这一轮不推送。一个新主题是一条订阅生命周期，还要与 `squads.state` 对账；代价（桌面上的改动要等手机下一次读）写在了契约里，这一侧照它实现，用下拉刷新和每次 live 边沿的重读代替。

## Consequences

- `hello` 的 cap 数组多一个名字，`minor` 不动；凡是钉住整份 cap 数组、或按"我后面还有几个名字"取位置的测试都要跟着改（`Envelope`、`SnapshotSince`、`PendingCardRetention`、`Commands`、`FrameDeflate`、`DeepHistory`、`AgentChannel`、`TopicThread`）。这是追加能力的固定成本，改动都是同一处偏移。
- 这一页现在有 `SquadsStore` 自己的状态（一次读取、一份能力答案、两个 in-flight id），与 transcript、看板、jobs 都无关；它不挂任何订阅，因为 §27 没有主题。宿主重启后新增/修改的小队要等手机下一次读（进页面、下拉、或链路重连）。
- 退役删掉约 4,900 行已跟踪代码（`Remote/App` 四个文件 + `RemoteKit` 的 `AgentDirectory` + 两份测试 + `BoardRules.MemberDeletion`），新增的小队面约 2,200 行（协议 + 三个界面文件 + 测试），净减约 2,600 行：Agents 面不再依赖看板快照，看板读失败也不会让这一页空掉（反过来也一样）。
- **线上的两小队截图这一轮没有拿到**：真机装的是这一版，宿主可达（配对中继，`hello ... minor=14`），但它**没有** `squads.v1`——DSH 进程还是重启前的桥。按交付口径停在"已构建、已安装、已启动"，真机截到的是能力缺席那张图：`docs/evidence/2026-10-21/2026-10-21-squads-capability-absent.png`（标题 Agents、空状态 "This host has no squad channel" 与说明，底部 Agents 选中）。宿主重启后同一台设备再跑一次 `-WhaleTab agents` 就能补上列表那张图，代码不需要再改。
- 未证明：成员卡与运行历史在真机上的排版（只有编译与单元测试覆盖）；`squads-unavailable` 的空状态只由测试钉住；窄屏（375pt）证据依旧做不出来（本机只有 402pt 的真机）。
