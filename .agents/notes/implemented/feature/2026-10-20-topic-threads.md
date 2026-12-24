# Agent Note: 手机上的话题线程

Status: implemented

## Problem

一段长对话里，人常常想就其中一个话题往深里聊。以前只有两个不合适的办法：在主会话里直接问，把主线拖到别的地方；或者新开一个空会话，把上下文丢掉，靠粘贴重建。前者打断主线，后者要求人做搬运。

手机端另外还有一个既有的概念也叫 "Thread"：宿主派一个子代理去干活，它的发言落在父会话的流里，点开能读那个子会话（[2026-10-18-ios-subagent-threads.md](2026-10-18-ios-subagent-threads.md)）。它和"就一个话题继续聊"是两件不同的事——一个是宿主在花钱跑的子任务，一个是人自己开的续聊——但界面上曾共用同一个词，于是"开一条 thread"到底指哪件事，读的人无法从词上分辨。

这次变更同时解决两件事：让主会话能在某个话题上叉出一条自己的会话，并把两个概念分开命名。线路契约见 [protocol-v1.md §21](../../../../docs/protocol-v1.md)。

## Decision

**话题线程 = 宿主的 `session.fork`，不是客户端自己造的会话。**

- 新方法 `session.fork`：请求 `{sessionId, atSeq?}`，应答 `{sessionId}`，逐字取自宿主 `SessionForkValue`。叉出来的会话就是普通会话，续聊走既有 `session.prompt`，读历史走既有 `session.snapshot`——**没有新主题、没有新会话类型**（[ProtocolV1.swift](../../../../ios/Sources/RemoteKit/ProtocolV1.swift) 只加一个能力名与一个方法名常量）。
- 为什么必须由宿主 fork：只有宿主能复制"这条会话到此为止的全部上下文"。客户端能做到的只是把可见行重新拼一遍，那既不是同一份状态，也会在工具结果、被裁剪的历史、模型选择上失真。所以这条路的代价是**要等桥侧实现**，收益是叉出来的会话与在桌面 fork 出来的完全一样。
- `atSeq` 是**精确包含**的水位：长按某条消息 "Start a thread from here" 带的就是那条消息的 `seq`；顶部 "New thread" 不带，由宿主挑切点。为了这一条，转写行补了可选的 `seq`（[Transcript.swift](../../../../ios/Sources/RemoteKit/Transcript.swift)）：wire 上没有别的字段能指认"操作者正看着的那一行"。

**血缘记在手机本地，不写宿主、不跨设备。**

- 账本是纯值类型（[TopicThreadLedger.swift](../../../../ios/Sources/RemoteKit/TopicThreadLedger.swift)），一个持久化键 `WhaleTopicThreads`，单条 `{id, parentSessionId, atSeq?, title?, createdAt}`，按创建时间倒序，上限 200 条。它只读本地，不做任何网络写。
- 为什么不去问宿主：wire 上的 `r` 只有子会话 id，宿主不报告父会话，也没有"我的父会话是谁"这类方法。要让宿主记住血缘，就得改宿主核心，而这次的三条决定里明确不这么做。于是两种诚实的选择摆在面前：客户端自己记（并且界面如实说"本机记录"），或者干脆不做。选了前者，因为线程头要挂在转写里，就必须有个本地的东西知道"这条头属于哪个子会话"。
- 代价写清了：换机、重装、清库之后血缘就没了，子会话本身还在。线程头因此永远标注"On this phone"，时间也是本机时钟，不冒充宿主的 `childCreatedAt`。
- 锚点三态是这一块的降级规则：有对应行就画在它下面；没有 `atSeq` 画在末尾；`atSeq` 在本页找不到（历史被截断或换了会话）就**挪到末尾并写明锚点不在本页**，不静默丢弃（[TopicThreadAnchors](../../../../ios/Sources/RemoteKit/TopicThreadLedger.swift)）。
- 落盘顺序是硬约束：fork 成功 → 写账本 → 才允许打开子会话；失败只把宿主原文显示出来，账本不留半条（[SessionStore.startTopicThread](../../../../ios/Sources/RemoteKit/SessionStore.swift)）。
- 未公告 `session.fork.v1` 时**一帧都不发**：守卫在 store 里，入口在界面上是禁用态并给出原因（[TopicThreadView.swift](../../../../ios/App/TopicThreadView.swift)），照 §17 的 `+` 四态写法。

**子代理线程改名为 "Subagent runs"，只是文案。**

- 折叠、订阅、并发上限、失败判定全部不动；[ToolCardView.swift](../../../../ios/App/ToolCardView.swift) 与 [SessionToolbarSheets.swift](../../../../ios/App/SessionToolbarSheets.swift) 改了标题、单复数、空状态与无障碍句子，[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的控件标题随之改成 "Subagent runs"。
- 为什么必须改名：两个概念都要在同一个工具栏里出现（"跑着的子代理有几个" 与 "我要从这里叉一条"），共用一个词会让"点这个会发生什么"变成猜谜。改的是词，不是行为——一条单测专门钉住折叠行为没被改名带走。

## Alternatives considered

- **客户端自己"叉"：复制可见消息到新会话再发送。** 落选：复制出来的不是同一份状态，工具结果、被裁剪的历史、模型与思考档位都会丢；而且它需要客户端编造一次 prompt，那正是"结论自动回传"那类不可靠的搬运。
- **不加 `atSeq`，只允许从宿主默认切点 fork。** 落选：人的意图几乎总是"就从这一条开始"，没有 `atSeq` 就只能开在会话末尾，长按那条消息的入口也就不存在了。
- **把血缘存到宿主（或桥）上，跨设备可见。** 落选：要改宿主核心，超出这次决定的范围；而且"这台手机上我叉过什么"是本地事实，与宿主无关。
- **不记血缘，靠 `session.list` 里 fork 出来的会话自己冒出来。** 落选：fork 子会话在名册里与普通会话无异，无法知道它属于哪条转写的哪一行，线程头就画不出来。
- **让子代理线程继续叫 Thread，话题线程换别的名字（例如 "Topics"）。** 落选：用户定的词是话题线程；而且两个概念里"由人开、可以继续聊"的那个更配得上 thread 这个词，子代理那边本来就该叫 run。
- **把 `atSeq` 做成"从这条之后"（排他）。** 落选：契约写的是精确包含；而且排他语义会让"从这条开始"的第一句话消失，读起来像丢了一行。

## Consequences

- 宿主没有 `session.fork` 时，这个功能是禁用态加一句真话，不是失败条。桥侧实现合入前，端到端 fork 只能靠 fixture 验证（本机没有服务 §21 的桥）。
- 账本上限 200 条，溢出丢最旧——一条 `atSeq` 早已不在任何可加载历史里的记录，留着也只能被画在末尾并注明锚点不在本页。
- 转写行多了一个可选 `seq`：旧缓存解码为 `nil`，那些行不提供"从这里开线程"的入口，其余行为不变。
- 子代理线程的改名会牵动 UI 测试里的两个字符串断言；行为断言一条没改。
- 线程头只在本机存在，所以"这条会话是从哪来的"在另一台设备上永远不会有答案，这是刻意的。
