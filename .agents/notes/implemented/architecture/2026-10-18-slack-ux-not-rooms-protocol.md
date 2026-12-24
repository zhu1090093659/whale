# Agent Note: 借鉴 Slack 的 UX，不借鉴它的协议

Status: implemented

## Problem

用户的判断是：Slack 好用，@ 能让 agent 去做事，群聊与部门也能照搬；但真正值得借鉴的是它的 **UX**。问题是一个 iOS 遥控器该借多少。

事实分两半。这个 app 里没有一处引用 Slack。协议 v1 的事件流也没有作者字段（`ProtocolV1.DeltaKind` 只有内容类型）。子代理的轮次按设计只记在派生它的会话里，手机读不到（`SessionHistory.swift` 的 `HistoryExplanation`）。

按 v1 草案，这该新增一套 `rooms.v1`。核实真实 durable 日志后前提变了一半：**有**来源事实（`data.source.kind` 与 `role`），`agent-message` 还带 `senderSessionId`；父子关系是名册一等字段；子代理的对外发言已经在父流里，**内部过程不在**。所以缺的是呈现与一条读取管道，不是整套房间协议。

## Decision

已按 M0a（呈现 + 透出）与 M0b（放宽跟随）交付，两侧合起来才成立：

- **host**（`dsh-web`，已本地快进合并进 `dev`，tip `824badf57`，含提交 `ff340d698` 与 `824badf57`）：`hello.r.minor` 1→2 并公告 `capabilities`；`user-message` 增加可选 `actor`（机械派生，未知 `source.kind` 逐字成 `system`，不可读则整个键省略）；新增 delta kind `subagent`（`callId` 只在同 turn+step 恰好一条 `tool/call` 时给出，否则省略）；跟随门禁放宽并加父子校验。规格见 [protocol-v1 §13](../../../../docs/protocol-v1.md)。
- **客户端**（本仓 `dff3f2e`）：解码 `actor` 与 `subagent`，把线程当成父流上的一次折叠（上限 3 条同时展开），展开即发一次 `session.snapshot`、收起即取消，baseline 合并而不清空已有头行。实现细节见 [手机上的子代理线程](../feature/2026-10-18-ios-subagent-threads.md)。

三处与原案不同，记录在此免得读者以为按原案落的：

1. 不新增 `rooms.v1`：实测显示来源事实已存在，改协议是在为呈现问题付协议成本。
2. M0 拆成两步：M0a 只渲染父流已有的事实，不动任何裁定；M0b 才放宽 `session-not-followable`。
3. 授权规则比"放宽"更严：子会话的名册行**不**构成授权，父解析不出即拒——否则一次被拒的读取会在重试里教会连接读它。

## Alternatives considered

- **新增完整 `rooms.v1`（v1 草案路线）**。为一个呈现问题新增方法、主题与分页语义；核实后放弃。
- **照抄 Slack：频道是主对象，@ 直接起 agent**。@ 变成零成本按钮、频道事实上成为授权来源、没有终止条件。落选。
- **不做线程，只把子代理折叠成缩进块**。没有头行摘要与订阅边界，回答不了"这个子代理在干什么"。落选。
- **把看板卡片当线程**。看板按交付物组织、线程按对话组织，硬合并让"闲聊"与"待办"打架；门禁机制借用，实体不合并。落选。
- **只做只读线程，永不派活**。保住了不变量，也确实是 M0a 的形态，但用户要的是 @ 能真的干活；作为第一步保留，作为终局落选。
- **线路层面被否的两个方案**（`subagent.events` 新方法、把子事件镜像进父流）记在 host 侧那条记录里，不在本文件重复：`dsh-web` 仓库的 `.agents/notes/implemented/architecture/2026-10-16-remote-bridge-protocol-v1.md`（跨仓，不做相对链接）。

## Consequences

- 线路只加一个 kind 与一个可选对象，方法集不变；老客户端按未知 kind 忽略，`actor` 是不读即忽略的键。
- 客户端线程上限 3 条同时展开；线程不写入离线转录缓存，冷启动先只有行、头行等 baseline 到达。
- **未验证**：本机桥仍是 `minor=1`，因此"真 host 服务 `subagent.thread.v1` → 真手机"的端到端没有被跑过；一条连接同时持有父流与子流的广度只是设计断言，未观察；真机未测（仅模拟器，软件签名）。
- **行为收紧**：父会话在名册里解析不出的子会话，改动前能读、现在答 `session-not-followable` 且不打开流。
- **布局取舍**：线程视图写在 `ToolCardView.swift` 内而非新文件，因为 `Whale.xcodeproj` 逐个枚举 App 源文件，新增文件就要重生成工程；代价是那个文件变长。
