# Agent Note: 注入上下文块折成一行

Status: implemented

## Problem

DSH 宿主把每轮要用的上下文以 `user/message` 注入：workspace instructions、runtime
snapshot、skills 目录、可用工具清单，以及各种 `<system-reminder>` 提醒。手机端把收到的
一切都当人写的消息画，于是一条五万字符的提醒整段挂在「You」标签下面，真正要说的话被自
己的上下文挤出了屏幕。

线路是冻结的，缓存里的旧 transcript 也必须照常解出来：既没有字段说明哪条 `user/message`
是注入，也不能为它新增一个。种类只能在渲染时从文本本身推导。

## Decision

新增 [InjectedContext](../../../../ios/Sources/RemoteKit/InjectedContext.swift)：纯解析，
无 UI，无第三方依赖。

- **只认整条框架**：trim 后以 `<system-reminder>` 开头、以 `</system-reminder>` 结尾才算一块。
  只有开标签、只有闭标签、闭标签后面还有字、标签出现在句子中间，都不是块——消息里的标签是
  人打的字，不是待剥离的标记。
- **正文还原**：块内字面的 `<\/system-reminder>`（宿主转义形式）还原成 `</system-reminder>`，
  框架本身在还原前就被切掉，所以一次也不会把正文当成框架尾。
- **前缀表**（判定顺序即下表顺序；先剥框架，再按正文开头认种类）：

  | 正文开头 | 标签 | slug |
  |---|---|---|
  | `The following workspace instructions` | Workspace instructions | `workspace-instructions` |
  | `Current runtime context.` | Runtime context | `runtime-context` |
  | `A skill is a reusable set of task-specific instructions` | Skills | `skills-catalog` |
  | `The available skill catalog changed` | Skills | `skills-catalog` |
  | `The following tools are available in this session` | Tools | `tool-list` |
  | `[Working Context:` | Working context | `working-context` |
  | 其余整条框架 | System reminder | `system-reminder` |

  runtime snapshot 与 `[Working Context: …]` 宿主是**不带框架**发的，所以这两条按同一条前缀规则在
  不带框架的整条文本上判定；其余通常带框架，带不带都按正文开头认。skill 目录有两个开头——静态
  清单与"目录换版"的替换清单——它们是同一个种类。
- **技能块按自己的包装认，不按前缀认**：宿主把一次加载渲染成一整条
  `<skill_content name="…">…</skill_content>`（`skill` 工具的返回值与 `/name` 的注入共用同一个
  `renderSkillContent`），所以 trim 后整条以该开标签开头、以该闭标签结尾才算一块。缺 `name`
  属性、只有开标签、闭标签后面还有字、标签出现在句子中间，都不是——判据与框架那条同源。种类
  `skill-content`，标签 `Skill`，并携带 `LoadedSkill`：名字取 `name` 属性原文，描述取
  `<skill_instructions>` 里标题之后的第一段。
- **摘要**是字符数（多行时补「· N lines」）：一行内、任何字号都放得下，且它正是这条块该被
  收起的理由。技能块不用摘要：名字加描述首段比字符数更能回答「要不要展开」。
- [TranscriptItem.author](../../../../ios/Sources/RemoteKit/Transcript.swift) 在 `sourceKind`
  为 `user` / `user-approval` 时先问一次解析器：能解析成注入块就是 `.host`，否则仍是
  `.person`。真人消息里提到标签不会改变归属。`sourceKind` 为 `im`（官方 `@deepseek-ai/dsh-im`
  投递时在 `MessageSourceMap` 注册的 `source.kind`）的 `.user` 行走 [IMMessageEnvelope](../../../../ios/Sources/RemoteKit/InjectedContext.swift)：
  它不是宿主提醒，而是 IM 会话发言，桥按冻结规则把非 `user`/`user-approval` 的 `source.kind` 归成
  `actor.kind = system`，若按通用 `.some -> .host` 兜底会把真人的飞书提问判成机器备注，再被
  [ActivityLayout](../../../../ios/Sources/RemoteKit/SessionWork.swift) 折叠进「本轮过程」。
  除整条消息全部由 `self="true"` 的 `<im-message>`（机器人自己发出的回显）组成时记为 `.host` 外，
  这类行记为 `.person`，作为主时间线的用户气泡留在过程折叠之外并打断相邻过程组，与
  [会话过程收进时间线](2026-12-30-session-work-surfaces.md) 的「进入会话先看发言与回复」一致；
  气泡与摘要预览用 `displayText` 去掉 `<im-chat>` / `<im-message>` 外层标签并按 `&lt;`、`&gt;`、
  `&quot;`、`&amp;` 顺序还原一次实体（`&amp;` 最后替换，`&amp;lt;` 不会变成 `<`），其余行 `displayText` 即 `text`。
- [TranscriptRow](../../../../ios/App/SessionDetailView.swift) 加一条分支，用同文件的
  `ContextBlockRow` 画：默认收起，展开状态是视图局部 `@State`（不持久化），行头是字形 +
  种类标签 + 摘要 + `DSFoldChevron`，点开用 `Text` 画完整正文、可选中、不截断。标识符
  `context-block-<slug>`，`accessibilityValue` 为 `expanded` / `collapsed`，并带 hint。

## Alternatives considered

- **在线路或缓存里加一个 kind 字段**：线路已冻结，加字段等于改协议；旧缓存没有该字段，还要
  写迁移。而被放弃的正是「渲染时推导」这条零成本的路径。
- **把 `source.kind` 里所有非 `user` 的值都当人话**：`session-auto-resume`、`runtime-meter` 与各类注入
  同样是非 `user` 的 `source.kind`，放开会把重启恢复提示和计量行放回主时间线当真人话；只对官方
  `dsh-im` 注册的 `im` 值开例外，并由 `self="true"` 排除机器人自发回显。
- **只按 `source.kind` 分类**：宿主确实会给出 `runtime-context`、`skill-catalog` 这类值，
  但注入块经常戴的就是 `user`（这条改动的验收用例本身也以 `sourceKind: "user"` 断言归属）。
  只看 sourceKind 会漏掉这些块，整段 XML 仍然挂在「You」下面。
- **全文搜索并剥掉 `<system-reminder>` 标签**：会把真人消息正文里的标签剪掉，等于用渲染层
  改写别人的话。
- **用 MarkdownUI 渲染正文**：机器写的上下文会被当成标题、引用和代码块来排版，形状失真；
  这里要的是原文可读，`Text` 就够了。
- **摘要取首句**：正文常以标签或标题开头，"首句" 还得猜一个截断宽度，放不进一行；字符数精确、
  一行内恒定。
- **保留「You」标签、只做折叠**：归属仍然是错的，而归属正是这条改动要修的另一半。
- **把技能块并进「System reminder」**：折是折了，可行头只剩「System reminder · 12475
  characters」，用户仍要逐条展开才知道加载的是哪个技能；名字正是这类块唯一有价值的标签。
- **描述取技能文件 frontmatter 里的 `description`**：宿主渲染正文前已经剥掉 frontmatter，
  手机永远看不到那个字段（本机真实块可直接证实），拿它当数据源等于实现一个空分支。
- **展开时用 MarkdownUI 渲染技能正文**：同 2026-10-20 否掉正文 Markdown 的理由——机器写、
  给模型读的指令会被排成标题、引用和代码块的样子，形状失真；而且同一个折叠行的两种状态会因此
  换排版引擎。
- **只按 `source.kind == "agent-instructions"` 分类技能块**：注入块经常戴 `user`（本仓旧用例
  也以 `sourceKind: "user"` 断言归属），只看 sourceKind 会漏掉它们，整段 XML 继续挂在「You」下。

## Consequences

- 识别是启发式的：真人若把一条完整的 `<system-reminder>…</system-reminder>`（或一条以
  `Current runtime context.` 开头的完整文本）原样贴进来，它会被收起并记成 Host。接受这个
  代价——整条框架本身就是宿主的写法，而这层不读任何别的证据。
- 同一页出现两个同类块时共用 `context-block-<slug>` 这个标识符，UI 用例按第一个匹配。
- 折叠行不显示时间：行头按设计只有四件东西，再塞一枚时间戳就把摘要挤掉了。
- `author` 现在对每一条 person 行多做一次前缀检查；它走 `Substring`，不复制正文，代价是常数级。
- 回合轨的标签也跟着改了口径：[SessionDetailView](../../../../ios/App/SessionDetailView.swift) 的
  `excerpts` 现在按 `row.author == .person` 挑"这一轮的人话"，不再读 `isFromPerson`。原因是宿主
  的自述不可靠：`docs/evidence/raw/20261019T125158Z-measure-device.log` 里 seq 9 那条 workspace
  instructions 提醒（50,330 字符）戴着 `actor.kind == "human"`，[SnapshotRenderer](../../../../ios/Sources/RemoteKit/Transcript.swift)
  照抄成 `fromPerson: true`，于是那一轮若没有别的真人话，标签就是提醒的开头。`fromPerson` 的写入
  语义（快照与实时流两处）、`TurnCursor` 与线路都没动：它仍是宿主自述的原文，只有渲染层改用认得
  整条框架的 `author` 判定"这是不是人话"。改完之后全仓只剩 `author` 自己在"没有 sourceKind 的旧
  缓存"这一分支里读 `isFromPerson`。
- 前缀表里有两条是照着本机真实会话日志补出来的，不是从需求里读来的：
  `~/.dsh/sessions/--Users-zcl-code-iphone_remote_use_dsh--/*/session.v4.jsonl.zstd` 里 12,400 字符
  的 skill 目录换版提醒以 `The available skill catalog changed` 开头（先前落进「System reminder」），
  每轮 100–200 字的 `[Working Context: …]` 不带框架（先前 `parse` 返回 nil，又被当成真人正文挂在
  「You」下面）。两条现在都进了解析器与用例。
- `[Working Context:` 判的是**精确前缀**，不是"以 `[` 开头"：同一批日志里 39 行含
  `[设计系统出口] …`（其中 4 行是 user 角色），按方括号形状判会把它们折成上下文块并记成 Host。
  方括号是人的排版习惯，不是宿主的签名，只有宿主自己写的那几个字算证据。代价是宿主若改了这行开头
  （全角括号、加前缀词），它会退回真人正文——已知的可观察退化，改法是把新开头补进表。
- 线路、缓存与持久化字段一律未动，旧 transcript 照常解码；展开一条五万字符的块由 `Text` 一次
  排版，收起时只占一行。
- 技能块的折叠行是两行：名字（chip 字号）+ 描述首段（meta 字号，`lineLimit(2)`），描述左缘与
  展开后的正文同一条内容边；其余种类仍是「标签 + 字符数」一行。标识符
  `context-block-skill-content`，`accessibilityLabel` 连描述一起读。
- 描述首段的两条规则来自真实块（本机 `06247d09-93be-48c0-b3e1-a8fc31089346` 会话日志里
  `cf` 技能的 5,092 字符块，实测解析为 `Skill` / `cf`）：**按列折行的中文行不插空格**（两边
  都是非 ASCII 就直接相接，否则 `3000+ 操作）、` 与 `默认` 之间会多出一个句内空格）；首段超过
  240 字符按词切并补省略号，剩下的宽度截断交给视图的两行上限。
- frontmatter 由宿主剥掉，这条是实测事实而不是契约：若上游哪天不剥了，折叠行会引用到 YAML 头。
  已知退化，修法是给 `LoadedSkill` 补一段前言识别，而不是把 Markdown 引进来。
- `skill` 工具的**返回值**走的是工具卡那条路（`sourceKind` 为 `ptc-mode`/`tool`，作者是
  `.tool`），这次没有动它：同一份 `<skill_content>` 若出现在工具卡里仍原样显示。边界是注入行，
  不是卡片。
- 没有 `name` 属性的整条包装不折：折叠行没有一个能写的标题，退回原文（作者仍是 Host）。
