# Agent Note: Markdown 渲染换回 MarkdownUI

Status: implemented

## Problem

上一轮的表格修复是自研的：`MarkdownBlock.table` + `MarkdownProse`（见
[2026-10-17-ios-markdown-tables-and-user-message-delta](2026-10-17-ios-markdown-tables-and-user-message-delta.md)）。
当时之所以自研，唯一原因是 GitHub 不可达、MarkdownUI 解析不了——不是因为它更合适。

网络恢复后，自研那条路的短板就摆在那了：表格没有对齐、单元格内不支持嵌套块、任务列表与删除线没有，
而且这套解析要自己长期维护。

## Decision

换回 `gonzalezreal/swift-markdown-ui` 2.4.1（底层 `swiftlang/swift-cmark`，与官方客户端同一套 cmark-gfm）：

- 正文从 `MarkdownProse(text:)` 改为 `Markdown(item.text)`，接入点收敛到 `SessionDetailView` 一处。
- 删掉 `Remote/Sources/RemoteKit/Markdown.swift`、`Remote/App/MarkdownProse.swift` 及其 7 条解析用例。
- `project.yml` 声明该包，工程用 xcodegen 重新生成；首次解析慢（三个仓），解析结果随工程一起提交，后续构建不再联网。

## Alternatives considered

- **保留自研块解析**：无依赖、离线友好，但表格能力只有"能显示"，且要自己维护一套 Markdown 子集。落选。
- **继续用 Foundation 的 `AttributedString(markdown:)`**：只做 CommonMark，表格根本没有，正是上一轮被指出的缺陷。落选。
- **只把表格交出去、正文仍自研**：两套解析并存，边界更模糊。落选。
- **GRDB 一起换回**：它需要联网解析，且带 `SQLiteCustom` 子模块（Xcode 解析时强制拉取），缓存已经用系统 `libsqlite3` 稳定工作。保持现状，见 [2026-10-17-ios-tool-cards-and-transcript-cache](2026-10-17-ios-tool-cards-and-transcript-cache.md)。

## Consequences

- 依赖 +1（MarkdownUI，连带 swift-cmark 与 NetworkImage）；`RemoteKit` 变回"不含任何渲染"，测试 142 条。
- 首次解析必须联网，且本机当时克隆吞吐极差（26MB 约 8 分钟一仓）——所以解析结果 `Package.resolved` 与工程一起提交，避免每次构建重拉。
- 表格、代码块、任务列表、删除线、嵌套内容一起回来；工具卡片仍是自研（DSH 专属载荷，没有可复用的库）。
- 上一轮那条记录里的"表格自研成块"因此被取代，仅保留为当时网络受限条件下的取舍证据。
