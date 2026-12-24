# Agent Note: 手机上的子代理线程

Status: implemented

## Problem

子代理的对外发言本来就在父会话的流里：一条 ``user/message``，``source.kind`` 是 ``agent-message``（带 ``senderSessionId``），结束时是 ``subagent-settled``。改动前客户端把它们一律画成"用户消息"，读不出是谁说的、属于哪一次派活；子代理自己的内部过程在协议 v1 下又读不到，点进子会话只得到一块"读不到"的空白（[SessionHistory.swift](../../../../ios/Sources/RemoteKit/SessionHistory.swift) 的 ``HistoryExplanation``）。于是父流被一串来路不明的行淹没，子会话是一个空房间。

这与 [plan-ios-rooms.md](../../../../docs/plan-ios-rooms.md) §4 的诊断一致：缺的是**呈现**，外加一条已冻结的裁定要放宽；不是一整套房间协议。提案见 [2026-10-18-slack-ux-not-rooms-protocol.md](../../implemented/architecture/2026-10-18-slack-ux-not-rooms-protocol.md)，本条记录的是 §9 里 M0a 与 M0b 的客户端一侧如何落地。

## Decision

**线路只加三处，全部是追加，且只有一处是新 kind。**

1. 能力名 ``subagent.thread.v1``（本仓 [ProtocolV1.swift](../../../../ios/Sources/RemoteKit/ProtocolV1.swift)）。host 侧的 ``hello.r.minor`` 由 1 提到 2，客户端自己发的 ``minor`` 仍是 0 —— 与 ``board.v1`` 的先例一致：客户端只追加能力名，不宣称自己会说一套新语言。客户端不校验 host 的 minor，也不据它开界面，界面只由数据驱动。
2. ``user-message`` 增量新增可选 ``actor``：``{kind: human|agent|system, sourceKind, sessionId?, label?}``。客户端把这张表当作**机械映射**实现了一遍（[SubagentThread.swift](../../../../ios/Sources/RemoteKit/SubagentThread.swift) 的 ``MessageActor.derived(fromSource:)``）：``user``/``user-approval`` → ``human``；``agent-message`` 与 ``subagent-settled`` → ``agent`` 并取 ``senderSessionId``；其余一律 ``system`` 且 ``sourceKind`` 原样保留。**没有默认丢弃的分支**：表里没有的 kind 得到 ``system``，消息照旧渲染。
3. 新增量 kind ``subagent``：``{childId, label?, mode?, callId?}``。``callId`` 是这条 kind 存在的理由 —— 只有它能说"线程挂在哪张卡下面"，歧义时 host 省略而不是猜。客户端对称地处理：没有 ``callId`` 的线程照样存在，只是没有锚。

**客户端把线程当作一次纯折叠，而不是第二份状态。**

- ``SubagentThreads`` 是值类型：``catalog`` 登记/刷新（``childId`` 是身份，重复的 catalog 不开第二个线程），``reply`` 按 `seq` 去重后追加，``settle`` 既追加终止行又改状态。发言行、终止行、子会话过程行分三处存：加载到的子会话**已经包含**它说过的话，所以两者只画其一，避免同一句话出现两次。
- 锚定按 ``callId``；没有已知 call 的发言**自成一组顶层线程**（``callID == nil``），由 ``SessionDetailView`` 画在转写末尾。既不丢，也不编造父节点。
- 终止只有一条：``subagent-settled`` 落在对应线程里成为唯一的结束行。host 没有给 ``sessionId`` 时，只有"恰好一个线程还在 running"这一种无歧义情况才归给它；两个线程都在跑时保持原样留在父转写里 —— 归错比不归更糟。
- 失败态只从机械证据来：派活的那条 ``tool/result`` 报错即 ``failed``。**没有**用"tool 返回了"来判 settled：``continuable`` 模式下 spawn 调用立刻返回，子代理还在后台跑。
基线替换的是**行**，线程则做合并：host 的裁剪 entry 白名单不含 `subagent/catalog`（[protocol-v1 §13.6](../../../../docs/protocol-v1.md)），照搬"整体替换"会在重连时把卡片还在屏上的头行全部抹掉。已知的子会话保留自己的活动行与状态，只有基线新命名的那个以 `restored` 补进来；在飞的子请求一律取消，因为它们问的是已被替换的那条连接。

**展开 = 订阅，收起 = 中止。**

- 展开发一次 ``session.snapshot``（协议 v1 里快照就是订阅，没有单独的 follow 方法），走上层已有的请求路径；收起就把那条请求的 ``Task`` 取消，交付回调因此不会再触发。一次展开只发一次请求：loader 在 ``inFlight`` 里有记录时直接忽略第二次。
- **并发上限 3**（``SubagentThreads.concurrentLimit``）。超过时关掉最早的，而不是拒绝最新的一次点击：拒绝会让操作者点了一张不动的卡片，而"最旧的那条让位"是有界且可预期的。被挤掉的 id 由折叠的返回值给出，store 据此精确取消那一条订阅。
- 读取失败（包括 host 仍旧回答 ``session-not-followable``）会把线程自己收起来并在头行下写一句为什么：一个永远"加载中"的头比一句拒绝更糟。
- 离开会话、以及任何新基线，都会取消全部在飞的线程请求。

**没有新增写路径。** 手机仍然不执行任何模型调用与工具调用，仍旧不链任何传输框架；本次没有新增方法名、主题名或信封字段。

## Alternatives considered

- **新造 ``rooms.v1`` 或新的消息容器**。被否：来源事实与父子关系都已经在线路上，缺的是呈现；协议只在撞上硬缺口时补那一处（[提案](../../implemented/architecture/2026-10-18-slack-ux-not-rooms-protocol.md) 与 plan §1 的结论）。
- **让客户端只读 ``actor``、不在本地实现那张推导表**。被否：同一个 ``user/message`` 有两条到达路径（增量负载、快照记录），只认一种写法会让另一条路径上的发言全部掉回普通行；两处都读、且缺失时按同一条机械表推导，才不会因为 host 少附一个对象就改变语义。
- **用 ``subagent/catalog`` 的到达顺序猜锚点**（挂在最近一条 tool/call 上）。被否：那正是 host 在歧义时拒绝做的事；客户端照做等于把猜测固化到界面上。没有 ``callId`` 就不锚。
- **用 ``tool/result`` 判定线程结束**。被否：``continuable`` 模式下调用立即返回回执，子代理仍在后台工作，这会把还在跑的线程提前画成结束。
- **超上限时拒绝新的展开**。被否：见上，操作者的最新一次点击必须有结果；关闭最旧的一条同样保证了"手机不会持有无界数量的流"。
- **收起时丢掉已加载的子会话行**。被否：那些行是这个连接真读到的内容，收起一次就把它们折掉，会让收起看起来像失败；再次展开本来就会重新取基线。
- **在 App 侧新增一个 Swift 源文件放线程视图**。被否：``Whale.xcodeproj/`` 由 ``project.yml`` 生成且按文件枚举，新增 App 源文件必须重新生成工程；线程视图与它所属的卡片是同一个对象，因此放进已有的 [ToolCardView.swift](../../../../ios/App/ToolCardView.swift)。

## Consequences

- **默认折叠**，所以常态是零额外流量：一条父会话即使派活十次，也只有十行头。头行给三件事：agent 名（或 ``childId`` 末 8 位）、状态（``restored`` / ``running`` / ``settled`` / ``failed``）、事件数或已跑的秒数。
- **一个线程一个终止行**：线程结束必有结果行（完成或失败），失败的线程不会静默消失 —— 派活的 ``tool/result`` 报错即 ``failed``，host 的结束通告即终止行。
- **未读按 ``seq`` 判定**，没有新造已读状态机：终止行的 ``seq`` 就是终点，重复投递同一 ``seq`` 是幂等空操作。
- **子会话仍可能读不到**：本条只把裁定交回 host —— ``parentSessionId`` 指向已授权会话的子会话变得可跟随，其余仍回答 ``session-not-followable``，客户端把它显示在线程头行下。``HistoryExplanation`` 一字未改，它现在只在真正被拒时出现。
- **跟随的粒度**：展开会对子会话发一次 `session.snapshot`。host 侧的规格写明"一条连接本来就能同时持有多个会话流"（[protocol-v1 §13.6](../../../../docs/protocol-v1.md)），因此展开不应顶掉父会话的实时流。这一条**没有在本机端到端验证**：本机桥仍报 `hello.r.minor=1`、且不认 `subagent.thread.v1`，线程展开目前只在 DEBUG fixture 上跑通。若 host 实际只允许一个 follow 会话，症状是展开期间父转写停止增长 —— 这是真机联调时要先看的一点。
- **同一份数据两条渲染路径**：父转写不再显示 agent 的发言与结束通告，它们只在各自线程里。操作者读父会话时看到的是"卡片 + 线程头"，要读原话得展开 —— 这是"线程不淹没频道"的代价。
- ``ThreadFixture``（DEBUG）是这些形状的唯一来源：它由本机一次真实的 probe 运行逐字节摘出（父会话的 spawn 调用、``subagent/catalog``、发言、结束通告；子会话的两轮事件），唯一加工是把 host 推导出的 ``callId`` 附到 catalog 条目上。它能编译进 DEBUG 构建，release 里不存在。
