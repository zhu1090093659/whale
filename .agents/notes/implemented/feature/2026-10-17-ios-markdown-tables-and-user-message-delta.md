# Agent Note: 手机端的 Markdown 表格与"别人发的提示词"

Status: implemented

> 其中的表格决策已被 [2026-10-17-markdownui-restored](2026-10-17-markdownui-restored.md) 取代：
> 网络恢复后换回 MarkdownUI（cmark-gfm）。本记录保留为网络受限条件下的取舍证据；
> 用户消息增量那一半仍然有效。

## Problem

两件都在真机上被指出来过：

- **GFM 表格没渲染**：正文里的 `| 场景 | 断言 |` 与 `|---|` 原样铺在屏幕上。原因是 Foundation 的 `AttributedString(markdown:)` 只做 CommonMark，表格是 GFM 扩展；官方客户端基于 cmark-gfm，所以它有表格。
- **订阅期间收不到别人发的用户消息**：桥的增量只有 5 种（`text`/`reasoning`/`tool-call`/`tool-result`/`turn-end`），**没有用户消息**。所以手机停在某个会话上时，在桌面敲的提示词永远不出现——只有重新拉基线才会出现。客户端解析本身没问题：本机 `session-36159093-…` 的投影里 19 条 `user/message` 全部能渲染成 user 行。

另外一条实测到的链路限制：快照裁剪虽然保留 `user/message`，但超帧预算时丢的是**最老的整轮**，所以长会话开头的提示词不在首页（客户端往回翻页能补）。

## Decision

- **表格自研成块**：`MarkdownBlock.table(header:rows:)`，判定条件是"这一行是单元格行，且下一行是分隔行"（因此解析循环改成带索引的前瞻）；单元格按 `|` 拆分，支持 `\|` 转义。视图用等宽单元格 + 自动换行，不做横向滚动——手机上模型写的表格是 2–4 列文字，横向滚动会把最该看的那列藏起来。
- **客户端先认 `user-message` 增量**：`ProtocolV1.DeltaKind.userMessage` + 行列表规则 `appendUserMessage`（结束前面仍在流式的块）+ 用例。宿主侧一补上增量，手机端不需要再改一行。
- **消息文本读取收成一处**：`SnapshotRenderer.messageText`（`text` 字段或 `content` 的 text 块拼接）被快照与实时两条路径共用，避免两条路径各读一套形状。
- **宿主侧四项进任务看板**：用户消息增量 `b4ac4e69`、附件 `38f8948c`、权限模式 `c3c74d04`、模型与档位 `20aeb72b`，外加输入框控制条的 UI/交互卡 `78aae04c`；每张卡写清了协议方法、边界与验收证据。

## Alternatives considered

- **等网络恢复换 MarkdownUI（cmark-gfm，表格/代码块齐）**：仍是首选，但施工时 GitHub 整体不可达（`github.com`/`raw.githubusercontent.com` 全部 000），不能为一个渲染库让仓库构建不了。表格先自研补上；换回来的接入点仍是 `MarkdownProse` 一个文件。
- **客户端自己补用户消息**（轮询 / 每轮重拉基线 / 请求尾页）：`session.snapshot` 在协议 v1 里就是订阅且返回整条基线，每轮重拉代价过大；`session.history` 只能向后翻；行没有线上身份可合并。结论是客户端补不了，必须宿主加增量，所以只做了"客户端先认"这一半。
- **表格横向滚动**：见上，手机上等于把内容藏起来。
- **表格做对齐标记**：分隔行的 `:` 只用于识别，未渲染对齐；手机列宽有限，对齐带来的收益小于多一套状态。

## Consequences

- `RemoteKit` 149 条测试全过（新增表格 3 条、用户消息增量 1 条）；真机构建安装启动通过。
- 单元格内不支持换行与嵌套块（列表/代码），模型极少这样写；表格无对齐。
- 附件（`image` 块）在 user 行里仍不显示：这是附件卡的范畴，不是本轮能补的。
- 在宿主补上 `user-message` 增量之前，手机上的用户消息只来自两处：手机自己发的（本地回显）与重新拉取的基线。
