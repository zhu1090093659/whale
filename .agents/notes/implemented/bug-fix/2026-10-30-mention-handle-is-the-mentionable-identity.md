# Agent Note: 可被 @ 的标识是 mention_handle，不是 github_username

Status: implemented

## Problem

hub 给账号绑定成员的 `github_username` 是刻意不可提及的占位串。GitHub 登录关闭的部署里，成员照样绑在 Whale 账号上，
但那条 `github_username` 不指向任何 GitHub 身份，§7 按它解析出来的 `@` 谁也收不到。
App 侧读句柄的三处都读它：People 行与成员选择器打印的 `(@handle)`、issue 页评论框的提及菜单与插入草稿。
结果就是这类部署里没有任何人能被 `@`：菜单不画按钮（句柄是空串），或者插进草稿一个解析不到的 `@`。

## Decision

hub 新增 `members.mention_handle`（团队内唯一、清洗成小写 `[a-z0-9_-]`），作为"可被 @ 的标识"的唯一来源；
迁移与解析由 hub 侧另一路同时落地。App 侧只按这个契约接上，不改形状。

### 1. 解码

[TeamHubWire.swift](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubWire.swift) 的 `TeamMember` 增加 `mentionHandle`（线字段 `mention_handle`，`String?`）。
老 hub 不发这个键、hub 给还没句柄的成员写显式 `null`，两种都解成 `nil`，都不是解码失败：可选属性走 
合成 `Decodable` 的 `decodeIfPresent`，没有为此手写 `init(from:)`。

### 2. 唯一的句柄规则

[TeamPeopleRow.handle(of:)](../../../../ios/Sources/RemoteKit/TeamHub/TeamPeopleRow.swift) 是这条规则唯一的家：先 `mention_handle`，
为空才退回 `github_username`（老 hub 唯一的句柄），两者都没有就是 `nil`。行、`label(of:)`、`TeamMember.label`、
[issue 页的提及菜单](../../../../ios/App/Team/TeamIssueDetailView.swift) 都走它，所以"能不能 @ 这个人"在四个位置同一个答案。
两者都没有时不画提及按钮：宁可少一个，也不插一个服务端解析不到的 `@`。

第三条答案是"语法读不完整"：句柄字符集里没有点。点在散文里是句末标点，`"ping @mei."` 与句柄 `mei.` 靠正则永远分不开；
放宽语法要么提到一个不存在的人，要么把句末标点吞进句柄。所以 hub 把 `mei.lin` 规范成 `mei-lin`（连字符在散文里没有第二种读法），
App 侧 §7 的语法保持 `(?:^|\s)@([a-zA-Z0-9_-]+)` 不动。
仍带点的 `mention_handle` 按"不可提及"处理：`handle(of:)` 用同一条语法回读这个句柄，回读不出整串就是 `nil`，
不画按钮、不插入，且不退到 `github_username`。截断成 `@mei` 最危险——那是另一个真实成员，而行里仍写着 `@mei.lin`。

### 3. 解析侧同时接受 github_username

[TeamMention.mentions(_:in:)](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubWire.swift) 是解析侧的另一条：`mention_handle` 命中即可，
同时接受 `github_username` 作为兼容输入（§7 服务端仍解析它）。
[TeamHubStore](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubStore.swift) 的 `comment.created` 收件箱提示改用它——只取 `github_username` 的旧写法，
会让一条服务端已经投递进收件箱的提及在本机不算提及。

### 4. 注释把字段钉住

四处注释写明"可被 @ 的标识是 `mention_handle`，不是 `github_username`"：wire 的字段、行模型的 `handle(of:)`、
提及菜单的 `ForEach`、store 的收件箱提示。下一个人不必再从 §7 反推该拿哪个字段。

## Alternatives considered

- **B：只用 `mention_handle`，不给 `github_username` 兜底**。落选：早于这一列的老 hub 只发 `github_username`，
  那样一提及按钮全都不见了——一个比缺陷更安静的回归。兜底是"少一个按钮"与"全都没有按钮"之间的差别。
- **C：两者都没有时仍画按钮，插入 `@`**。落选：插进草稿的是一个解析不到的串，发出去的评论谁也不会被通知；
  一个按下去什么都没有发生的按钮，比没有按钮更难解释。
- **D：在每个视图里各自判空**（提及菜单、People 行、两张选择器各写一份）。落选：这正是本次要收掉的形状，
  四处规则各写一遍，改一处漏三处；行模型已经是这一页的写法。
- **E：插入侧也去掉 `github_username`，只在解析侧兼容**。落选：hub 未升级的部署里 `mention_handle` 根本不存在，
  插入必须还能用它，服务端也仍接受它（兼容输入）。
- **F：把点留在句柄字符集里，靠正则的贪婪与边界去分句末标点**。落选：`"see @mei.lin."` 这一段里，点既可能是句柄的一部分，也可能是句号；
  任何一种正则都要在两者中赌一个，赌错的代价分别是"提到不存在的人"与"把句号插进句柄"。用连字符替点，语法保持简单且无歧义。
- **G：带点的句柄截断到第一个点之前**（`mei.lin` 读作 `mei`）。落选：那是另一个真实成员的名字，
  插进草稿就等于把一个提及发给错的人，而行里还显示整串。

## Consequences

- GitHub 登录关闭的部署里成员终于可以被 @：菜单插入与行里打印的都是 `mention_handle`，服务端按它解析。
- 老 hub 的行为逐字不变：没有 `mention_handle` 时退回 `github_username`。
- [TeamPeopleRowTests.swift](../../../../ios/Tests/RemoteKitTests/TeamPeopleRowTests.swift) 新增 7 条（全仓 1485 条，原有 1478 条一条未删、断言未改）：
  `mention_handle` 在时用它；为空或缺席时退回 `github_username`；两者都没有时 `handle(of:)` 为 `nil`（提及菜单因此不画按钮）；
  缺 `mention_handle` 的老 payload 仍能解码；`TeamMention.mentions(_:in:)` 命中 `mention_handle` 且仍接受 `github_username`；
  带连字符的 `mei-lin` 插进草稿后按整串回读（证明语法读得完整）；带点的 `mei.lin` 判为不可提及，且不退到 `github_username`。
- 句柄字符集定为 `[a-z0-9_-]`，点被规范成连字符；App 侧 §7 语法 `(?:^|\s)@([a-zA-Z0-9_-]+)` 因此保持原样，没有跟语法改动。
  代价是带点的老句柄会变成"不可提及"，这是刻意选的：截断或放宽都比少一个按钮糟。
- 取代了 [2026-10-30-team-people-row-names-the-account.md](2026-10-30-team-people-row-names-the-account.md) 第 5 节里
  "§7 的提及靠 `github_username` 解析"这一句；该节其余结论（按钮只给真句柄、`label` 转调行模型）不变。
