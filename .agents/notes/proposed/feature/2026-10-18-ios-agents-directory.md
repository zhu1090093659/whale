# Agent Note: 用看板卡当公司成员，派活不再逐次审批

Status: proposed

## Problem

用户要一个 Agents 界面：像公司通讯录，有部门、有成员，一个 CEO 日常接任务并分派给成员或部门，成员要能持久、能互相配合。

真正要先答的不是界面，是身份：DSH 里没有"一个员工"这种对象，只有 agent 预设、会话、子代理、看板卡。把哪一个当作成员，决定了后面所有事。

同一个问题上一轮已经给过一半答案：[借鉴 Slack 的 UX，不借鉴它的协议](../../implemented/architecture/2026-10-18-slack-ux-not-rooms-protocol.md) 与 [plan-ios-rooms.md](../../../../docs/plan-ios-rooms.md) 定过"部门不是新实体""协议只在撞上硬缺口时补那一处"。这次要接着那条线，回答三件它没答的事：成员是什么、派活由谁批准、花费用什么兜。

## Proposal

见 [docs/plan-ios-agents.md](../../../../docs/plan-ios-agents.md)。四条主张：

1. **成员 = 一张看板卡**，字段已齐：角色 `mode`、脑子 `model`、写权 `permission`、连续性 `reuseSession`、汇报线 `parentId`、部门与章程 `tags[].promptPrefix`（[BoardModels.swift](../../../../ios/Sources/RemoteKit/BoardModels.swift)、[BoardAction.swift](../../../../ios/Sources/RemoteKit/BoardAction.swift)）。零新实体、零协议改动。
2. **部门 = tag**，不建部门父卡——本机 `maxSubtaskDepth = 1`，三层组织今天建不出来。这是观测出来的形状，不是偏好。
3. **派活全自动**，取代 [plan-ios-rooms.md](../../../../docs/plan-ios-rooms.md) §6 第 2 条「每一次 @ 派活都必须经人批准」。用户明确选择全自动，代价写进 Risks。
4. **花费硬闸归宿主**，手机只读、只能打断；界面必须显示"宿主没在上班"这类真值。

## 已落地的第一刀（2026-10-18）

M1a 已实现并验收：`RemoteKit/AgentDirectory.swift`（226 行）把 `BoardSnapshot` 折成「部门 → 成员」的纯值；`AgentDirectoryTests` 12 条测试固定了分组、未分配桶、total order、在岗三态、`skippedReason` 透出、退化输入与重名可见。`swift test` 是 360 tests / 45 suites，348 条基线无一回归。它仍是 `proposed`，因为界面（M1b）还没到。

落地时改掉了提案期的一处设计，记在此免得读者以为按原案落的：**在岗与宿主醒没醒是两个事实**，不能压成一个判定。`presence(of:)` 现在只看卡自己的列——`running` 即在岗，只有 `status` 是本构建没学过的取值时才叫 unknown；宿主整体状态由 `boardPhase(of:)` 逐字透出，怎么读它留给界面。原案把两者压在 `presence(of:power:)` 里，后果是一个明明躺在 `todo` 的成员在快照缺少 power 块时被报成"未知"——把已知的事实说成不知道。

M1b 紧接着落地：第 4 个标签（Tasks 之后、Settings 之前）在 `Wordbook Demo` 上真实渲染——宿主卡显示 `active` 与 "The host is at work."，并把 "Link live-unpaired · unpaired. This board was painted from disk" 一起写出来；空态写明"板上 6 张卡、无一携带 agent 标签"，四种空态各自命名，没有一种被假成员填过。编译由验收方在独立目录 `build/DDVerify` 跑出 BUILD SUCCEEDED，截图为 `Remote/build/screenshots/agents-directory.png`（`build/` 被 gitignore，证据留在本机）。这张宿主卡已在同日被删掉，理由与代价见 [删掉 Agents 页宿主状态卡](../../implemented/simplification/2026-10-18-agents-host-card-removed.md)。

一条过程事实值得记，免得下一个人误判：交付方第一次交的**同一路径截图是全白的**，原因是拍在首帧之前，不是渲染缺陷。把它当作缺陷会去改一段本来正确的代码。

M2 随后落地：Agents 页有了建成员的入口与表单（名字、部门、章程、写权），校验在构造 action 之前就拦住——名字空、章程空、部门名只有 `dept:` 前缀而没内容，三种情况一个字节都不发出去。写走 `board.apply(.createTask(...))`，与看板"新建卡"同一个动作，没有新增连接。写权阶梯沿用 `BoardRules`：高于部署默认的档位是禁用态并带原因；角色与工作区在宿主没有目录时交给宿主默认，不让操作者手打 id。闭环截图 `Remote/build/screenshots/agents-new-member.png`：表单提交后 `Growth` 分组下出现 "Di · pricing"，其余分组与未分配桶不受影响。

M3 已实测（2026-10-18，用户授权的最小实测）：在真看板建了 CEO 卡（`agent` + `dept:Office`）与一张活卡（`parentId` 指向它），跑了一次。活卡 22 秒 `succeeded`；CEO 会话里 `task_board_get` 与 `task_board_list` 共 8 次——它不是靠标题猜，是真的去读卡。两处真问题同时暴露：

1. **本机没有 Agent Teams 服务**，`task_board_run` 对 `teamRun` 卡直接拒绝（`Agent Teams is unavailable in this deployment`）。所以 CEO 只能是单跑卡，`reuseSession` 反而生效，§3.4 那条"协调与记忆二选一"在本机无意义。
2. **活卡的产出不回流**：父卡只看得到 `succeeded`，子卡的答案是它自己会话里的一条消息，卡的 `description` 仍是空的。CEO 当场发现这一点并自己重读源码收了尾。这条已写进计划书 §6 —— 活卡的章程必须要求把结论写回卡或落到文件。

M3.5 落地（用户反馈"建好的 Agent 点不进去"）：成员行原来是纯展示，整份代码里没有"卡片 → 会话"的先例可抄。现在 Agents 栈有了自己的 `NavigationPath` 与两类目的地——`AgentPostRoute(id:)` 到成员详情、`String` 到 `SessionDetailView`，所以卡 id 与会话 id 这两个同为不透明字符串的东西由**类型**分开，而不是靠前缀在视图里猜。详情页按 id 从 `board.snapshot` 取卡原文（章程、角色、写权、最近 5 次执行），有 sessionID 才给 "Open conversation"，没有就如实说没有可对话的东西。给 `AgentDirectory.Member` 加字段被否：它的职责是"一行画什么"，把整张卡塞进去会让每个拿它的地方都背上原文，也让折叠层多一份要同步的真相。

端到端对话已实测（2026-10-18）：模拟器用桥的 loopback 端点在内存里铸了一个一次性 bootstrap 令牌完成配对，走 `-WhaleSession` + `-WhalePrompt` 向 CEO 那张卡的会话发了"用一句话说明你现在能做什么"，它回："我现在能读着板上我的卡和子卡的标题、prompt 与结算状态，自己核对源码把话收口，再给一份文字汇总——不碰仓库文件、不新建卡。" 随后从 Agents 页的成员入口重进同一条对话，内容一致。证据：`Remote/build/screenshots/agents-live-reply.png` 与 `agents-route-to-chat.png`。

这条也说明一件事：`Automation` 里那两个 DEBUG 钩子的价值不只是截图方便——它们让"配对 → 开会话 → 发消息 → 看回复"整条链在没有手指的情况下可复现。

M5 落地：成员详情可以派活。派出去的是一张挂在成员下的子卡，它的 prompt 由 `BoardAssignment.prompt(note:)` 唯一构造——操作者的话在前，固定的结算条款在后，条款是常量、表单改不掉，界面上同时显示条款原文与**最终 prompt 预览**，所以"承诺"是屏幕上可核对的事实而不是注释里的愿望。卡的 `description` 故意留空：那正是这次要修的槽。成员页随后列出它的子卡（标题、列、条款标记、结论摘要），整行打开看板自己的卡详情。

M5 的结算条款在真宿主上被证伪，同一次变更里改掉。第一次实测：子卡照条款调了 4 次 `task_board_update`，全被拒，`description` 仍为空。原因是宿主的硬规则——`canEditTaskContent(task) = task.archivedAt === undefined && task.executions.length === 0`（`dsh-web` 的 `core/use-cases/task-update.ts:51`），注释写明"卡的内容是计划，执行开始后不得改变"。也就是说**一张卡跑过一次，title/description/prompt 就永久只读**，"把结论写回卡"在设计上不可能完成，那条条款让子会话白撞了四次墙。

改成今天就能守的要求：把结论写在**最后一条回复**里，一次说清做了什么、留下了什么、有没有没做完的。它同时也是宿主侧采集的入口——`dsh-web` 分支 `feat/execution-summary` 正在把结算时该会话的最后一条 assistant 消息落进执行记录的 `summary`，随快照透出。**手机这一版还读不到它**：`BoardExecution` 没有 `summary` 字段，所以成员页的结论行如实写"这一版不读记录里的结论"，等 RemoteKit 加上该字段，那一行改成读 `summary` 即可。

M7 把这条链补到手机：`BoardExecution` 解析宿主的 `summary { text, seq }`，形状不对只丢该字段、不连累执行与快照；成员详情多了一张 **Latest delivery** —— 来源行写清哪次执行、哪个 session、事件 seq 与结算时间，下面是那次运行的整段结论。跑过但没有正文时写 `This run recorded no body.`，并把"记录里没有"和"这次执行没说"分开说。空正文与字段缺席是两回事，各有测试。

至此"下属把结论交上来"在**手机侧**成立；父卡（CEO）仍然读不到——`summary` 没有投影进 agent 工具面，因为 `task_board_get` 一次列十次执行，全量投影会淹掉模型上下文。这一条留作待定。

M8 把 Agents 的主路径换成聊天（用户明确要求「点开某个 Agent 就进去跟他聊天，而不是建任务卡」）。成员行的落点由类型分开：有会话推 `String` 进聊天，没会话推 `AgentThreadRoute` 进说明页；档案退成聊天页右上角的 ⓘ，只剩 `AgentPostRoute` 一条入口。"有没有会话"的判定只有一个 fold（`AgentThread`），目录行、档案页、聊天页都调它，所以行上写的和点进去看到的不可能各说一套。

档案页这轮才真的可编辑，且按宿主规则分两档：执行参数（预设、模型、写权、工作区、会话复用、部门 tag 与前缀）随时可改；卡面（名字、描述、章程）在跑过一次之后只读，界面上给的是**理由加替代路径**而不是灰掉。写走既有的 `board.apply(.update)`，权限档位过 `BoardRules`。

M10 落地（用户定稿的形态）：Agent 页 = **最近那条会话本身**，上方一条可折叠的「Recent sessions」（最近 3 行 + Show all），底部输入框续最近那条。会话集合 = 该卡 executions 的 sessionID（倒序去重，每会话取最新一跑的 running/摘要/时间）∪ 本地新建的会话 id（`WhaleAgentLocalSessions` 单键）。折叠**就地展开**而不推列表页：条在会话头部，推一页等于把行又放回"目的地"，而这一条的用意正是"行已在眼前"。

同时接上了 §17 的客户端一半：`ProtocolV1` 增 `presets.list` / `session.create` / `agents.v1`，`BridgeClient` 每连接记一份宿主公告的能力，`SessionStore.createSession()` 在宿主没公告时**一帧都不发**、公告了才发空请求、被拒就照抄宿主原文。`+` 因此有四态原因（fixture / 未连上 / 未配对 / 宿主未公告），最后一条写明"重启到带 agent 通道的桥即自动可用"。**尚未验证**：宿主公告 `agents.v1` 之后新建会话成功那条路径只有代码与单测，没有运行时证据——要等重启。

预设选择器接上了 §17 的另一半（`presets.list` 的 `{presets:[…]}`）：名册**按连接读一次**缓存进 `SessionStore`，Agents 界面出现时按需取，链路掉线即失效、重连重取——注册表是那台 Mac 的事实，不是这份进程的。同一个进程里并发的第二次调用**等那一份已经在飞的读取落定**再返回（单飞，与 `refreshSessions` 同一手法）：既不因为多问一次就多发一帧，也不空手返回一个正要变成真值的 `nil`——目录页出现与表单落草稿发生在同一轮，而表单要按拿到的名册决定选哪个预设。落定太晚、套接字已经断掉的那份回包直接丢弃，不算缓存，留给下一条活链路重新取。宿主没公告 `agents.v1`、回包不成形、注册表为空这三种情况各自**一帧不发**（前两种连请求都不构造）并写明是哪一种，选择器整块不画，只留下"宿主决定"那段话。新建成员表单与成员详情的 Role 行共用这一份 `AgentPresetRoster`（解析与选择规则在 `RemoteKit/AgentPresets.swift`），所以两处不可能列出不同的预设，也不可能一处能选一处不能。默认选中取注册表的 `isDefault`，没有才回落到 `board.options.meta.cardDefaults.mode`（且仅当名册仍认得那个 id——选择器画不出的行不能被预选），两者都没有就不选，发送行为与接这一刀之前逐字一致。`broken` 的预设不滤掉：照画，带宿主原文的原因，禁用。手机修不了预设，选中它就是让宿主去跑一张它自己已经说跑不起来的卡；同理它也不参与默认选中，否则"禁用"会留下一条只能靠预选把坏预设发出去的路。

真机实测（2026-10-20，日志取自 App 自己的 EventLog）：宿主回包 9 行，id 依次是 `standard` / `ptc` / `minimal` / `cordis` / `liangshen`（`isDefault`）/ `xundong` / `michun` / `zhixia` / `luoqiu`，「寻冬」的 id 就是 `xundong`。同一条日志还钉死了 DEBUG 验收路径的一个坑：命令行 launch 时探针在 t≈0 就位，而这台真机的套接字要到 t≈7.2 s 才 live、才发出 `presets.list`（+7.8 s 拿到 9 行）。因此种子的建卡钩子**先等链路 live 且公告 `agents.v1`**（上限 15 s）再读名册并提交——早动手的后果是能力门返回空名册、并把 `board.apply` 撞在 `the bridge is not connected` 上，日志看起来像功能坏了而不是钩子太早。产品路径没有这段等待：人打开表单时页面早已在。

## Alternatives considered

- **成员 = 常驻会话**。有真实的 `agentRunning` 与完整历史，但它要求桥先透出预设目录（今天没有），且每个成员是一条常年闲置的会话——本机名册已经 929 条，这个数字会变成噪声源。落选，但 CEO 若要"随时能聊天"就得回到这条。
- **成员 = 纯视图分组**。零 host 改动、最快上线，但没有角色、没有章程、也没有地方落派活；等于只是给名册换了个名字。落选。
- **混合：CEO 用常驻会话，其余用卡**。看起来两全，实际是多一条特殊路径要维护，而"对接任务"本来就只有一个人做——留作后手，不进第一版。
- **新增 Agent 实体与协议**。为一个已经有四种载体的问题再发明第五种；上一轮的核实已经证明缺的是呈现不是事实。落选。
- **部门做父卡（CEO → 部门 → 成员）**。语义更整齐，但撞 `maxSubtaskDepth = 1` 的部署限制；要它成立就得改宿主配置，而配置不是契约。落选，等宿主放宽深度再议。
- **预设 id 手打，或让表单继续只有"宿主决定"**。手打是让宿主对着一个它自己解析、手机看不见的注册表去匹配，而预设的名字与"为什么坏"只有注册表有；继续只写"宿主决定"则等于用户换一台 Mac 就得改这张卡，而 §17.1 已经把名册递到手上。落选。
- **把名册当会话级事实长期缓存（跨连接、连磁盘）**。它是另一台 Mac 的注册表，写进缓存就会在换机后画出不存在的预设，且预设坏没坏随时间变。落选，只留本连接的内存副本。
- **每次派活仍要人批（rooms §6 原案）**。它保住了"沉默不是同意"，也确实是上一轮写下的硬规则；用户在这次讨论里明确选择了全自动，因此本条被取代而不是被忽略。**这条规则不是被静默改掉的**：新决定、代价与替代闸门（宿主侧花费硬闸）都写在计划书 §7。

## Acceptance criteria

- 通讯录里的成员数与看板里的成员卡数一致，不多不少；没有部门 tag 的成员归"未分配"而不是消失。
- 每单活产生一条真实执行记录；被拒后零进程、零花费。
- 在岗状态由 `BoardPower.phase` 与 `skippedReason` 说话，不是自造的绿点。
- 每个成员能回答"留下了什么"：一次 commit、一个文件，或一张验收卡。

## Risks

- **`prompt` 在执行后冻结**：成员卡只能承载固定的岗位说明书，每单活必须落成新子卡。于是"给员工发消息"这个心智模型在本方案里不成立——发的是活，不是话。
- **Lead 只拿到子卡标题**（已核实，计划书 §3.4）：子卡的 prompt 发给 teammate，description 谁都不发。派活的成败落在标题写得够不够清楚，以及 Lead 会不会真去读细则。
- **`reuseSession` 与 `teamRun` 不能兼得**（已核实，计划书 §3.4）：同开时宿主静默忽略 reuseSession，于是带队的成员没有跨次记忆，公司的记忆只能是看板本身。
- **全自动 + 全员 workspace-write 是不可逆组合**：花费硬闸卡得住钱，卡不住破坏。安全边界只能是"每成员钉自己的 workspace"加章程禁令，这两条不落地就不该开全自动。
- **成本在硬闸之前不可见**，全自动等于一个看不见花费的按钮。
- **深度 1 是部署配置不是规格**：宿主上限是 3。把"只有两层"写进界面文案会把配置当契约。
