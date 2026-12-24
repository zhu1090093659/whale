# Agent Note: 代码行摊出内层调用的种类，思考行的标记换成 atom

Status: implemented

## Problem

PTC 宿主上，模型的几乎每一步都是一次 `run_code`：一段 TypeScript，里面才是真正做事的 `tools.bash(...)`、
`tools.read(...)`、`tools.job_output(...)`。手机上这一行只写 "Code"，展开后是一整段代码块，
要读代码才知道它跑了命令、读了文件还是改了东西。官方客户端在同一行下面把每个内层调用摊成一行：种类词、图标、说明。
[工具行改称工具族名称](2026-10-19-tool-rows-name-the-family-and-fold.md) 给外层调用起了族名，内层调用还没有。

另外，思考（reasoning）行的标记是 Iconoir 的 `.brain`，用户要换成 `.atom`。

## Decision

- **客户端解析代码体**：`ToolPresenters.innerCalls(in:)` 只对 `run_code` 扫源码里的 `tools.<name>(…)`，
  按出现顺序产出 `ToolBlock.calls([ToolCallLine])`，放在代码块**之前**；代码块照旧保留。一条都扫不出来时正文与改动前逐字一致，不加空块。
- **扫描口径**（`SourceScan`，词法级，不是解析器）：
  - 单引号、双引号、反引号字符串整体跳过，反斜杠转义生效；`//` 与 `/* */` 注释也跳过，所以字符串或注释里的 `tools.bash(` 不算调用。
  - 名字必须是字面量：`tools` 前面不能是标识符字符或 `.`，后面紧跟 `.` 与标识符再到 `(`；`tools[name]`、变量、拼出来的名字一律跳过，不猜。
  - 从 `(` 起按圆括号配平切出实参，配平时同样跳过字符串与注释；没闭合（流式截断）就取到末尾。
  - 说明取实参对象顶层的 `description` 字面量；没有就按族取主语：命令取 `command`，读写编辑取 `file_path`/`path`，
    搜索与找文件取 `pattern`，联网搜索取 `query` 或 `queries` 的首项，子代理取 `agent_id`，`job_output` 取 `job_id`，
    `todo_write` 数 `todos` 数组的元素写成 "N items"（与 todos 卡头同一口径），`skill` 取 `name`；未知工具用它自己的名字；
    都取不到就用族的词。值是变量或表达式时不算字面量，按取不到处理。
  - 上限 `innerCallLimit = 12`，超出直接丢弃，剩下的仍在代码块里可读。
- **族表补两项**：`job_output` → `jobOutput`（"Read output"，`text.alignleft` / Iconoir `.alignLeft`），
  `job_list` → `jobList`（"List jobs"，`list.bullet.rectangle` / `.list`）。`ToolKind` 因为要进缓存而改成 `Codable`，
  解码不认识的词落到 `.other`，不让整张卡解码失败；`ToolBlock` 只加 case，既有 case 的编码不变。
- **渲染**：每行 = 图标放在卡头同宽的 `statusSlot` 槽里、`Space.s` 间距，所以种类词和卡头的标题落在同一条边上，
  行本身从正文左边界起，没有手工 padding；种类词 `l4` + `tertiaryLabel`，说明 `l3` + `onSurface`，折叠态一行、溢出时右缘淡出，展开给全文（[2026-10-29 取代](2026-10-29-call-lines-fade-not-wrap.md)），行距 `Space.xxs`。
  说明回落到族词本身时不再画第二遍（否则 "List jobs List jobs"）。
- **思考行**：`roleMark` 里 `.brain` → `.atom`，颜色与 `dsOpticalMark` 不变；`Remote/App` 里没有别处用 `.brain`。
- **已定假设**：种类词用英文，与 App 现有工具行口径一致；思考行图标用 `.atom`。

## Alternatives considered

- **只把行标题改成主导种类**（比如一段以 bash 为主的代码就叫 "Run command"）：一段代码常常同时读、跑、写，选一个当标题会把其余的藏起来，也不是用户选定的"像官方那样"。
- **等宿主在协议里补内层调用字段**：冻结的 [protocol-v1](../../../../docs/protocol-v1.md) 没有定义内层调用事件，补协议要宿主先改、再冻结一版，手机这边等不起；解析失败时照旧显示代码块，是现成的兜底。
- **正则一把梭、不配平括号**：`description: 'a (b)'`、`pattern: ')'` 这种实参里的括号会把切片切错，字符串里的 `tools.bash(` 也会被当成调用。
- **宿主已有的 `tool/ptc-dispatch(-start)` 条目——被推迟的更好来源**（实现时发现，不是用户给出的备选）。
  - 事实：宿主把 `run_code` 的每个子调用记成 `tool/ptc-dispatch-start` / `tool/ptc-dispatch` 持久条目（字段 `name`、`subCallId`、`arguments`、`isError`），
    [Transcript.swift](../../../../ios/Sources/RemoteKit/Transcript.swift) 第 677-690 行已经在读，但只有 `send_message` 落成行，其余进 `unknown` 集；
    [protocol-v1](../../../../docs/protocol-v1.md) 里没有这个事件名；[任务消息成为一等行](2026-10-19-task-messages-as-first-class-rows.md) 第 35 行记下 trim 基线不含它。
    它比源码多一样源码给不了的东西：每条调用真实的成败。
  - 本轮为什么不采用：非冻结规格，宿主可以改；裁剪页没有这类条目，同一张卡片会在首页有种类行、翻页后消失，一条会话出现两种渲染；
    还要把条目按父 `run_code` 调用归并，牵动 Transcript、Store、行模型三处，越出本轮的文件边界。也不与源码解析并存：两个来源同时在，一张卡片会把同一个调用打印两遍。
  - 什么会推翻它：`tool/ptc-dispatch*` 写进 protocol-v1 并进 trim 基线。那时把 `.calls` 的数据源从 `ToolPresenters.innerCalls(in:)` 换成这些条目即可，
    `ToolBlock.calls` 与界面不用动——解析只收在这一个入口里，就是为了换源时只换一处。

## Consequences

- **种类行常驻，代码与输出仍折叠**（第 2 轮返工）：`.calls` 那组行画在卡头按钮之后、`reopenControl` 与折叠正文之前，
  不随 `isExpanded` 出没；折叠正文只画其余块，展开后同一组调用不会打印两遍。空 `.calls` 被过滤掉，不留空档。
  理由：种类是这一行的摘要，和卡头 summary 同级，官方客户端也把它放在流里；卡片默认折叠，点开才看得见就等于没实现"一眼看出跑了命令还是读了文件"这个诉求。
  左边界仍是图标占 `statusSlot` 槽 + `Space.s`，种类词与卡头标题同一条边。
- 内层调用行没有自己的状态：源码只说了"要调什么"，没说"调得怎样"，状态仍只看外层卡头。
- 循环里的一次调用只算一行（按源码出现次数，不按运行次数）；模板字符串里 `${…}` 再嵌反引号这种写法会让扫描提前结束，最坏结果是少列几行。
- 证据：`make test` 新增四个用例（三条调用的种类与顺序、动态名/字符串/注释不算、超 12 条恰好 12、`.calls` 编解码往返）；
  可视化验收由调度方在 iPhone 17 真机上做，本记录不声称已看过渲染。
