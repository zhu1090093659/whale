# Agent Note: 选中回复片段并批注提问

Status: implemented

## Problem

读一条长的 agent 回复时，想就其中一句追问，手机上只能自己复述那几句，或者先复制再粘贴——复制粘贴把「哪一句」丢了，也让提问变成抄写。会话页顶部已经有「新话题线程」能从一条消息切出去继续聊（§21 `session.fork`），但切出去的理由常常是「这一段我想单独聊」，而入口只落在整条消息上。

## Decision

- **正文渲染分两层。** Agent 的连续正文块（段落、标题 1-6、有序/无序/嵌套列表、引用块、分隔线、行内强调与链接）改由 `UITextView` 承载（`DSProseRunView`）；围栏代码块与 GFM 表格仍由 MarkdownUI 的 `Theme.ds` 渲染。切分在 `ProseBlocks.split`，按行切块，每块保留自己的 markdown 源码。理由是选区只由 UIKit 文本视图上报：MarkdownUI 与 SwiftUI 的 `Text` 都不给选区，`TextSelection` 只挂在 TextField/TextEditor 上。
- **两个动作在系统编辑菜单里。** `textView(_:editMenuForTextIn:suggestedActions:)` 追加「追问」「开新线程」两项；选区文本与屏幕所见一致。
- **引用在输入框里是胶囊。** `ProseQuoteStrip` 与 `DraftAttachmentStrip` 同族，排在附件之上；点一下就地展开全文，各枚可单独删；目标不是默认值时条首先画一枚 `New thread` 胶囊，点它退回「追问」。
- **合成逐字节定义。** `ProseQuoteComposition`：每行加 `> `，原文空行留 `>`，块间空一行，提问在最后；`\r\n` 先折成 `\n`。两条路发的是同一段文本，差别只在收件人。
- **新线程复用 §21。** `startProseQuoteThread` 先 fork 在所有引用里最大的 `seq` 上，再向子会话 id **显式**发第一条 prompt；不走 `send(_:)`，因为它会读当前选中会话、往打开的会话里画乐观行，那样提问会落进被引用的那个会话。fork 失败不留账本行；fork 成功而首条 prompt 被拒则保留行并透出宿主原文。

## Alternatives considered

- **保留 MarkdownUI，长按消息进「选择并批注」页。** 多一次进出，不是原位选中；宝宝选了就地，宁可承担渲染搬家。
- **只对进入批注的那条消息切换渲染载体。** 同一条消息会在两种渲染之间跳一下。
- **引 `swift-cmark` 直接依赖做块切分。** Foundation 的 `AttributedString(markdown:)` 已经给出块结构（`presentationIntent`）与 GFM 表格，多一个直接依赖换不来能力。
- **连代码块与表格也搬进 TextKit。** 圆角代码底与表格边框在 `Theme.ds` 里逐项定义过，重画只剩回归风险，而它们本来不是批注对象。
- **引用以 `> ` 文本直接插进输入框。** 多条时删不干净，且引用与提问混成一段。

## Consequences

- 选区不跨运行段：被代码块或表格隔开的两段话不能连选。
- 只有**从第 0 列开始**的围栏与表格才单独切块。缩进的（列表项里常见的 2-3 格）与带 `> ` 前缀的留在正文运行段里，退化成等宽加底或 `" | "` 连接的单元格——这是切分器认出块边界的方式决定的，不是解析能力不足。
- 正文颜色固定为 `UIColor.label`：`UIViewRepresentable` 读不到 SwiftUI 的 `foregroundStyle`。当前只有 Agent 正文走这条路。
- 一条回复里两套渲染并存（正文运行段与 MarkdownUI 块），改一处只影响其中一块。
- 手指长按的系统菜单未在真机上实测：证据走 DEBUG 路径（同一个 delegate、同一个闭包）。拍照通路是 `-WhaleProseFixture old|new` 与 `-WhaleQuote ask|new`。
- 动态字体只验了 l1 与 l3。

方案与逐项渲染对照见 [plan-prose-annotation](../../../../docs/plan-prose-annotation.md)。
