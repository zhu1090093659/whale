# Agent Note: Subagent runs 列表的每一行都能打开那次 run 的会话

Status: implemented

## Problem

会话条上 `person.2` 打开的「Subagent runs」是一张列表，每行都和别处的卡片长得一样：标题、状态、事件数、耗时，同样的 `dsContentSurface` 圆角面板。但它点不动——没有 `Button`、没有 `NavigationLink`、没有 chevron、没有手势（[SessionToolbarSheets.swift](../../../../ios/App/SessionToolbarSheets.swift) 的 `ThreadRow` 当时只是一段 `VStack`）。

那条注释写的理由是把入口留给转写上那张 spawn 卡的展开头（[ToolCardView.swift](../../../../ios/App/ToolCardView.swift) 的 `SubagentThreadView`，`accessibilityHint("Opens this run's session")` 指的是就地展开）。理由只在"操作者已经滚到那张卡"时成立。列表恰恰是操作者**找**某一次 run 的地方——按名字、按状态、按耗时——找到之后没有任何下一步：关掉列表、回到转写、自己滚到那张卡。用户报的就是这一步：点不进去。

## Decision

**列表的每一行是一个按钮，点它打开这次 run 自己的会话页。**

- 行标签外面包 `Button(action:)` + `.buttonStyle(.plain)`，尾部一个 accent chevron，整张卡片 `contentShape(Rectangle())` 是点击面。与通讯录的行、任务板的卡同一套做法，没有新样式。
- 目的地是已有的 `SessionDetailView`，同一个 `.navigationDestination(item: $openThreadSessionID)`：话题线程推这一页，子代理的会话推的也是这一页。不新增第二套会话页。
- **列表先关，push 后发**：`ThreadsSheet` 把 `childID` 通过 `onOpen` 交回调用方，`SessionDetailView` 关掉 sheet，在 `onDismiss` 里把 `openThreadSessionID` 置为它。两条理由：
  1. 一个 store 只持有一个"打开的会话"（`SessionStore.open` 写 `selectedSessionID`）。在 sheet 里再开一页会话会顶掉下面那页的状态，sheet 关掉之后底层页面就成了别人的内容。
  2. 平台不允许在 sheet 上再开 sheet，而会话页自己带两个 sheet（权限、附件）。放进 sheet 里，那两个入口会静默失效。
  这与作曲家 sheet 交回附件来源的模式是同一条（`pendingSource` / `runPendingSource`）。
- 说明文案随之改口：从"run 只在转写那张卡上打开"改成"这张列表也能打开"。

## Alternatives considered

- **在列表里就地展开，复用转写里的 `SubagentThreadView`**。被否：同一个 run 会有两处可展开的入口，而展开状态与订阅是同 store 里的一份（`SubagentThreads.expanded`，并发上限 3），在 sheet 里开一条、关一条会改变转写上的显示。列表的用途是找到并进去，不是第二次读同一条内容。
- **把会话页 push 进 sheet 自己的 `NavigationStack`（`DSSheetScaffold` 本来就带一个）**。被否：见上两条——单会话 store，以及 sheet 不能套 sheet。
- **点行时回到转写、滚到那张 spawn 卡并展开它**。被否：需要一条"滚到某个 run 的锚点并展开"的新通路，而操作者要看的是"这次 run"，不是"回到它父亲会话的某一屏"。
- **保持只读，只在列表里加一句"请到转写里打开"**。被否：那正是用户报的缺陷，加一句说明等于把缺陷写成规格。

## Consequences

- 点行之后是**一页会话**，不是折页。子会话能否读到仍由 host 的裁定决定（`session-not-followable` 时那页显示 `HistoryExplanation`），与本条无关——至少它现在会给出答案，而不是没有反应。
- 列表不再是"只读清单"：`ThreadsSheet` 从此有一个必须由调用方提供的外部依赖（`onOpen`）。调用点只有一处，在 `SessionDetailView`。
- `SessionHeaderUITests.testTheBarCapsTheTitleAndCarriesBothControls` 追加了一段：行是可点的按钮 → 点它 → 列表消失 → 新页的 bar 上带着该 run 的子会话 id。
- 与 [2026-10-18-ios-subagent-threads.md](../feature/2026-10-18-ios-subagent-threads.md) 的关系：那条记录定的是"run 在转写里是一个折页、展开即订阅"，本条只补上"从列表这一侧也能进去"，折页、订阅、并发上限与状态词都没有改动。
