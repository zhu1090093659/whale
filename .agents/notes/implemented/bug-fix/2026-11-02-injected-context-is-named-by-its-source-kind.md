# Agent Note: 注入的上下文由宿主自己的 source kind 命名

Status: implemented

## Problem

折叠判据此前只有三种形状：整条 `<system-reminder>…</system-reminder>` 框架、整条 `<skill_content name="…">…</skill_content>` 包装，以及六条硬编码开头（[InjectedContext.swift](../../../../ios/Sources/RemoteKit/InjectedContext.swift) 的 `classify`）。宿主的注入家族远不止这三类：实测漏判的是 `compact-checkpoint` 那份 10,357 字符的检查点正文，它以 `This is an automatically generated checkpoint condensing…` 开头、没有任何框架；同样没有形状可依的还有 `repeat-tool-reminder`、`working-directory`、`model-selection`。它们全部落到 [SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的 prose 分支，被画成一张标着 Host 的平铺长文。

宿主自己就把这件事当缺陷。`@deepseek-ai/dsh-repeat-tool-reminder` 给自己的每条提醒打上 kind，源码注释写着「an unlabeled context would render as a user prompt in derived history」——「没打标签的上下文会在派生历史里显示成用户提示词」，与手机上的症状是同一件事。

而 `source.kind` 本来就在行上（`TranscriptItem.sourceKind`），只是没进判据：署名与画法各问各的，问的还都只是文字。

## Decision

一个块由它来自谁命名，文字只作回落。

- `InjectedContext.parse(_:sourceKind:)` 的判据顺序：整框 `<skill_content>` → 整框 `<system-reminder>` → sourceKind 白名单 → 六条开头。两个包装先行，因为它们各自带着能剥掉的标记和能引用的名字；kind 第三，因为它是发送方给自己的名字；文字最后，为没有 kind 的旧缓存与白名单外的 kind 兜底。旧的单参调用保持可编译（默认 `nil`），缓存里没有这个字段的行因此折叠行为一字不变。
- 白名单 11 条，一条一个 `Kind`。其中六条形状上本来就能折（`runtime-context`、`agent-instructions`、`skill-catalog`、`skill-invocation`、`liangshen-tool-catalog`、`liangshen-working-context`），进白名单是为了宿主改措辞时不再回退成平铺长文；另五条此前没有任何判据能折（`compact-checkpoint`、`working-directory`、`model-selection`、`repeat-tool-reminder`、`plan-mode`）。
- 新增 5 个 case，rawValue 就是宿主的 kind（`compact-checkpoint`、`working-directory`、`model-selection`、`repeat-tool-reminder`、`plan-mode`），折叠行 label 分别是 Checkpoint、Working directory、Model change、Repeated tool call、Plan mode。既有 7 个 case 的 rawValue 与 label 一字未动，可访问性标识符 `context-block-<rawValue>` 因此稳定。
- 两个生产调用点都把 kind 传进去：[Transcript.swift](../../../../ios/Sources/RemoteKit/Transcript.swift) 的 `author` 与 [SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的折叠分支。两处从此问同一个问题的同一个版本，「画成宿主块的行」与「署名宿主的行」不可能分叉。
- 整框之内，框架里的开头文字仍压过 kind：文字能命名块本身，kind 只命名发送它的子系统。
- 真人消息不折。`user` 与 `user-approval` 不进白名单，因此任何正文都不折；正文若整条命中框架或已知开头，仍按宿主处理，这是既有行为，一字未改。白名单之外的一切 kind 保守不折，包括 `dsh-session-title-llm`、`provider`、`fallback`、`model`、`agent-message`、`team-message`、`webhook`。

## Alternatives considered

- **继续堆前缀**（一类新注入加一句开头）。落选：前缀是宿主的措辞，不是宿主的事实；措辞会改，而每加一条都要重新对着 182 MB 的 `app.asar`（`@deepseek-ai/dsh-*`）与本机之外的 dsh-web 找句子。它漂移时静默失效，症状正是这次要修的这张平铺长文。kind 一次覆盖一个发送方的整族消息，与措辞无关。
- **「凡 Host 且超过 N 字符就折」**。落选：长度不回答来源。`agent-message`、`tool-jobs`、`webhook` 的长正文是别人写的或有人在等的消息，按长度折会一并折掉；`model-selection` 这种一句话通知又折不到。判据必须回答「谁写的」，不能回答「多长」。
- **用 `source.form`（`instructions`/`catalog`/`snapshot`/`notice`）判**。落选：`form` 是宿主 TypeScript 里的 `ContextFormed` 标记，宿主并不保证打——`working-directory`、`repeat-tool-reminder` 的 source 里就没有 `form`；而且行模型里还没有这个字段，那是另一轮协议与模型改动。
- **把 `goal`、`schedule` 一并折掉**。落选：这两族消息装的是这一轮的工作单——`renderGoalRoundPrompt` 的目标与自动续跑提示、schedule 的 reminder framing 里带着任务自己的提示词——折起来会把最该读的那段藏掉。
- **把 `user-approval` 折掉**（它确实是 `ContextFormed`）。落选：它是人按下同意这一动作本身，折掉等于把人的答复藏掉，与「绝不折真人消息」同一条线。
- **在 `Kind.glyph` 的穷尽 switch 里加 `default`**。落选：那会让下一个新 case 悄悄继承一个与它无关的字形；五个字形各写一行更贵，但把编译器这道检查留住了。

## Consequences

- 现在会折：上述 11 个 kind 的任意正文，包括 10,357 字符的检查点、没有框架的目录变更通知与模型切换通知。
- 仍然不折：`user`、`user-approval`、`goal`、`schedule`，以及白名单之外的一切 kind。`tool-registry` 走的是宿主的 `developer/message`，从来不是 user 行，也不需要条目。
- 测试：[InjectedContextTests.swift](../../../../ios/Tests/RemoteKitTests/InjectedContextTests.swift) 新增 6 条——11 行白名单逐条命中（kind、label、标识符、正文）、白名单与用例集合相等（防止白名单长出去而没人测）、真人消息不折、真人 kind 带着宿主文字仍折、未知 kind 不折、整框里的文字压过 kind。
- 未做：`liangshen-minimal-prompt` 没有进白名单。它的正文总是整框 `<system-reminder>`，形状已经覆盖它，加一条只会多一份要维护的清单。
- 仍存在的限制：白名单是手写的，宿主新增一类注入时它不会自己长大。新 kind 落地之前，那张平铺长文会以同一个形状再出现一次；这也是这条记录要留在这里的理由。
