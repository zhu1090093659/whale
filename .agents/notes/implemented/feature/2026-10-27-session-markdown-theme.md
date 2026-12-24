# Agent Note: 会话界面 Markdown 统一到一套 DS 主题组件，子 Agent 内容真正渲染

Status: implemented

## Problem

会话页里 Agent 写的 prose 有五个入口，渲染口径各不相同：assistant 正文与 relay 消息各自构造一次 `Markdown(...)`，
都吃 MarkdownUI 默认的 `.basic` 主题（标题 2em、引用斜体、代码块横向滚动、颜色全是库默认）；子 Agent 收尾通知正文、
子 Agent run 折叠区的 notice 行、折叠区每条 Reply / Settled 行以及 reasoning 行则是纯 `Text`，模型写的
`**What changed (11 files…)**`、列表与反引号原样裸露在屏幕上。同一个角色（Agent 返回的 prose）没有一套契约，
每个调用点各自为政，修一处漏四处。

## Decision

- **一个组件、一套主题**：新增 [Remote/App/DSMarkdown.swift](../../../../ios/App/DSMarkdown.swift)，
  `DSMarkdown(_ text:, level:)` 内部是 App 里唯一一处 `Markdown(text)`，套 `.markdownTheme(.ds)`、
  `.textSelection(.enabled)` 与左对齐撑满。`Theme.ds` 把 MarkdownUI 的每个块映射到 DS token：
  行内代码等宽加 `DSColor.surface2` 底；围栏代码块 `surface2` 底、`DS.Radius.chip` 圆角、`DS.Space.s` 内边距、换行不横向滚动；
  h1-h6 是 1.5/1.3/1.15/1/0.94/0.88em 加 `.semibold`，上下外边距取 `DS.Space`；引用块左侧 `DSColor.tertiaryLabel` 竖线、正文不斜体；
  列表标记用库公开的 `.discCircleSquare` / `.decimal` / `.checkmarkSquare` 三个 BlockStyle、项间距 `DS.Space.xxs`；表格单元格内边距 `DS.Space.xs`、单元格内换行；链接 `DSColor.accentText` 无下划线；
  分隔线 `DSColor.separator` 一像素 hairline。
- **语气归调用点**：主题不设 `ForegroundColor`，调用点的 `.foregroundStyle(...)` 照旧决定强弱，这是「同一组件、不同语气」的唯一手段。
- **字号归调用点，但以档位传入**：MarkdownUI 给每个文本 run 显式落 `Font.system(size:)`，从不读环境里的 `.font(...)`，
  所以「基础正文用 `.em(1)` 继承调用点 `.font`」做不到。改为调用点传 `level: .l1/.l2/.l3/.l4`，分别对应
  `DS.Typography.l1-l4` 底下的 body / footnote（medium）/ caption / caption2，按当前 Dynamic Type 档读出点值作为根字号；
  主题内部一律 em 相对值。默认档 `.l1` 与改动前 MarkdownUI 的 17pt 一致，assistant 正文视觉不变，且从此跟随 Dynamic Type。
- **接线**：assistant 正文（保留 `#if DEBUG` 的 `SessionSignpost.measure("transcript-prose", ...)` 包裹）与 relay 消息走 `.l1`；
  收尾通知正文 `.l3` + `secondaryLabel`；折叠区 notice 行 `.l4` + `secondaryLabel`；Reply / Settled 行 `.l3` + `onSurface`。
  reasoning 行**仍走纯 `Text`**，理由见 Consequences。toolCall / toolResult、diff、代码块、`ContextBlockRow` 与 user 行不是 Agent prose，不动。
- **已定假设**：收尾通知正文不按宿主措辞 "Its closing message:" 切分成「事实 + 报告」两段，整段按 Markdown 渲染。
  理由：这段文本在 RemoteKit 里就是一条 text，切分要依赖宿主的英文措辞，宿主一改字面就静默失效；整段渲染时那句引导语只是一段普通文字。

## Alternatives considered

- **每处各自 `Markdown(...)` 加局部修饰**：最省事，但正是现在的病根，五个入口五种口径，下一处新入口又会吃 `.basic`。否决。
- **流式期降级纯文本、落定后再渲染 Markdown**：会让增长中的行在落定瞬间整段重排跳动；而
  [流式帧证据](../testing/2026-10-22-session-ui-frame-lane.md) 已证明整段重解析单次落盘中位 0.214-0.265ms、不随行长放大，
  加上 `StreamCadence` 16/33/50ms 三档合批闸门，没有需要降级的性能问题。否决。
- **换库或自研切块 / 自研渲染**：MarkdownUI 底层就是官方客户端同款 cmark-gfm，GFM 表格、任务列表都有；换库要重新取帧证据，
  自研要重做表格与嵌套列表的布局，收益只是少一层依赖。否决，继续用 MarkdownUI，不加解析缓存、不动 RemoteKit、不加依赖。

## Consequences

- 行内代码只有底色、没有圆角与内边距：MarkdownUI 的行内代码是 `Text` 里的一个 run，`AttributedString` 表达不了圆角和 padding，这条契约做不到。
- 表格边框用 `DSColor.separator` 而不是「弱化的 `tertiaryLabel`」：DS 里没有 `tertiaryLabel` 的弱化 token，现造一个透明度就是新的魔法数字；
  `separator` 本来就是 DS 的弱化装饰线角色。
- 列表标记不手写：主题直接用库公开的 `.bulletedListMarker(.discCircleSquare)`（按层级 disc/circle/square 交替，库自己的
  `ListBullet` 按实际字号缩放）、`.numberedListMarker(.decimal)`、`.taskListMarker(.checkmarkSquare)`。标记不另设颜色，
  语气由调用点的 `.foregroundStyle(...)` 继承（收尾通知 `secondaryLabel`、Reply 行 `onSurface`），与正文同一语气。
- `Theme.ds` 保留 `@MainActor`。试过 `nonisolated(unsafe) static let ds` + `nonisolated static func makeDSTheme()`：构建失败，
  25 处 `#RegionIsolation` 错误，原文如 `non-Sendable 'some View'-typed result can not be returned from main actor-isolated
  instance method 'markdownMargin(top:bottom:)' to nonisolated context`——MarkdownUI 的 `markdownMargin` / `markdownTextStyle` /
  `relativeLineSpacing` / `markdownTableBorderStyle` 都是 View 扩展、随 iOS 26 SDK 的 View 落在 MainActor 上，在非隔离上下文里调不了。
  代价是全新构建在本文件留下 `#IsolatedConformances` 警告：16 条 `'some View'` + 8 条 `'some TextStyle'` 共 24 条诊断，
  落在 17 处位置（按 `file:line:col` 去重是 17，按诊断文本去重是 24；原始日志每条重复出现，`grep -c 'warning:'` 全工程计 151 行，
  按位置去重后全工程 37 条，其中本文件 17 条，其余 20 条是改动前就有的）。成因是主题闭包的 opaque 返回类型在
  MainActor 上下文里成立一致性，SE-0470 下被判为 isolated conformance，再交给库的非隔离 `BlockStyle` / `TextStyle` 存储。
  不影响行为；不改 `project.yml` 的 Swift 设置、不关警告，等 MarkdownUI 做 Swift 6 隔离适配后再清。
- reasoning 行不接入：`ReasoningRowUITests` 断言"活着的思考是一个固定高度窗口、正文是一块可测量的文本"，而 MarkdownUI 每个块各成一个 `Text`，
  `chunk-14` 那个元素于是从整块退化成最后一段（实测高度 117.7pt），`body.frame.height > window.frame.height` 当场失败。
  思考流也不是"Agent 返回的内容"，且窗口的跟随与折叠契约已有断言，所以这一行保持原样：`Text` + `DS.Typography.l2`。
- 收尾通知正文整段渲染的可见后果：CommonMark 的软换行把宿主那两行说明与子 Agent 报告合成一段（relay 卡片改前已是同一行为）。
  2026-10-27 由用户裁定接受合段、不做硬换行预处理——报告内部的空行段落、列表、代码块都不受影响，只有单换行不再断行。
- 新入口要显示 Agent prose 时只写 `DSMarkdown(text, level:)` 加 `.foregroundStyle`，不要再在调用点构造 `Markdown(`。
