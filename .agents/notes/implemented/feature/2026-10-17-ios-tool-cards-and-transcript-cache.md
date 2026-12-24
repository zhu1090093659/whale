# Agent Note: 手机侧的逐工具卡片、Markdown 正文与 SQLite 缓存

Status: implemented

## Problem

手机上的会话内容离官方太远，两处都被指出来过：

- **工具块**把参数 JSON 与工具自己的信封文本直接铺在屏幕上（截图里 `{"file_path": …}`、`<path>…</path><type>file</type><content>…`）。官方客户端对每个工具有 presenter，harness 只发 `data`、明确不做 UI 投影，所以这层必须由客户端自己实现。
- **正文**把 Markdown 原样显示：`**88.0pt → 53.0pt**` 的星号与反引号直接出现在屏幕上，而官方是渲染过的粗体与内联代码小块。
- **没有缓存**：`open()` 先 `transcript = []` 再拉整条基线，`closeSession()` 把行丢掉，所以每次打开都是全量重新加载与重新渲染。

实测（本机最近 6 个会话、1195 次工具调用）：`bash` 717 / `read` 95 / `run_code` 86 / `edit` 85，占 82%；结果全是工具自己的文本信封；只有 245/1195（20%）带官方 `meta` 呈现载荷，所以信封解析不可省。

## Decision

- **逐工具 presenter**（`RemoteKit/ToolPresenters.swift`）：按官方载荷形状搬 11 个工具——`read`→编号代码块（`meta.path/lines`，行号取自 harness 而非重数）、`edit`/`write`→`meta.diffs` 的差量块、`grep`→按文件分组的命中、`glob`→路径列表、搜索族→来源列表、`ask_user_question`→问答对、`todo_write`→清单、`skill`/`subagent`/图像生成各自成卡；shell 族（`bash`/`pwsh`/`run_code`）以命令开头、输出成第二块并带上退出码。没有 presenter 的工具走通用卡片：名字 + 参数摘要 + 结果文本，**永不打印原始参数 JSON**。
- **一次调用一张卡**：`tool/result` 按 `callId` 折进 `tool/call` 那一行（`TranscriptItem.card`），实时路径与基线路径同一套规则；卡片随会话一起缓存，所以 Codable。
- **正文 Markdown**：行内语法交 Foundation 的 `AttributedString(markdown:)`（粗体/斜体/内联代码/链接，代码片段补等宽字体），块级结构（围栏代码、标题、有序/无序列表、引用、分隔线）由 `Markdown.parse` 读出后由 `MarkdownProse` 布局。
- **缓存用系统 SQLite**（`import SQLite3`）：一张 `transcript` 表，主键 sessionID，存行 JSON、`lastSeq` 与 `hostUpdatedAt`；`open()` 先画缓存再对齐基线，基线落地与回合结束时落盘，`prune(24, 64MB)` 同时按条数与字节数淘汰。

## Alternatives considered

- **复用 MarkdownUI 2.4.1**（本来的首选，已经接进 `project.yml`）：实施时本机网络只剩 gitee.com 可达（`github.com`、`raw.githubusercontent.com`、`apple.com`、`registry.npmjs.org` 全部 `SSL_ERROR_SYSCALL`），Xcode 无法解析该包。为不让仓库处于"构建不了"的状态，撤下依赖，改走 Foundation + 自解析块；接入点收在 `MarkdownProse` 一个视图里，网络恢复后换回去只动这一处。
- **复用 GRDB.swift 7.11.1 做缓存**：`swift package resolve` 能离线命中共享缓存并通过 138 条测试，但 Xcode 解析 checkout 时强制 `git submodule update`——GRDB 带 `SQLiteCustom/src` → SQLiteLib——离线必然失败；把该 submodule 标成 `update none`、删 `.gitmodules` 都不起作用（Xcode 自己带参数跑）。系统 `libsqlite3` 是同一个引擎、零依赖、零联网需求，因此换成它，公开 API 与测试不变。
- **把呈现层放到宿主（bridge）侧**：协议 v1 只传 `data`，官方自己也不做 UI 投影；改宿主等于改协议，且会让其它客户端一起背这份 UI。
- **按 roster 的 `updatedAt` 跳过基线**：`session.snapshot` 在协议 v1 里**就是订阅本身**（没有单独的 follow 方法），跳过它就没有增量事件。快照即订阅是事实，所以"新鲜度判定"没有落点：一度写下的 `CacheFreshness` 与其用例被删除，缓存只负责"别让页面白屏"，不假装能省掉请求。
- **语法高亮用 Highlightr**：要到的是 JS 运行时 + 打包 highlight.js，收益只是配色，与"这个 App 只带协议"的取向不符，推迟。

## Consequences

- `RemoteKit` 138 条测试全过，新增：presenter 逐工具用例、Markdown 块解析、SQLite 缓存的往返/upsert/两种淘汰/损坏 blob、以及"调用+结果折成一张卡"与"编辑的 `meta` 走到 diff 卡"的端到端用例。
- 真实会话核对（`session-891f90f4-…` 的投影，337 行）：11 个工具全部出卡，`read` = "60 lines of 265" + 编号代码块、`edit` = "2 hunks" + diff、`grep` = "18 matches, 2 files"、`glob` = 14 条路径。
- **实时工具结果不带 `meta`**：桥的 `session.delta` 只发 `{callId, output, isError}`，所以实时卡片按文本兜底，重新对齐后才是完整卡片。要两边一致需在宿主侧补 `meta`（`dsh-web` 仓 `dsh-frames.ts` 一处），本仓不动协议。
- **未搬的官方层**：连续工具调用的"组标题"（官方 `group-registry`，截图里的"执行了命令并运行了代码"）只到卡片层为止；本轮不碰。
- 离线施工期间在 `/tmp` 里改过 Xcode 的包目录与 submodule 配置（构建产物，不在仓库），收尾已清理；仓库里的依赖清单没有任何远程包。
