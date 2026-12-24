# Agent Note: People 一行由 Whale 账号命名，空 handle 不再画一个孤立的 @，自己由 account_user_id 认定

Status: implemented

## Problem

真机截图上，团队页 People 一节里自己那一行是三行：`Owner (you)` / `@` / 空行。两处缺陷叠在同一行：

1. 第二行是 `"@" + member.githubUsername`。hub 对这个成员的 `github_username` 是空串，界面照样把 `@` 画出来——
   一个没有句柄的 `@`，比不画更差，它看起来像一个加载失败的身份。
2. 这一行用 hub 的 `display_name` 命名自己，而 hub 只知道"你是本团队的一个成员"：它给这一行的名字是 `Owner`。
   "我是谁"这台手机另有一个更权威的答案——Whale 账号会话里的 user，见 [AccountAPI.swift](../../../../ios/Sources/RemoteKit/Account/AccountAPI.swift) §4 的
   `GET /v1/me`。设置页的账号段早就在用这个名字，团队页却在用 hub 的。

同一型缺陷还留在两处无人认领的 `@` 上，以及一条从未被证明的等号上：

3. issue 页评论框的提及按钮把 `"@" + member.githubUsername` 当按钮标题，空句柄时它就是一个孤立的 `@`。
4. `TeamMember.label` 拼的是 `"\(displayName) (@\(githubUsername))"`，`display_name` 非空而 `github_username` 为空时得到
   `Name (@)`。上一条记录说它"全仓无人读"，那是错的：三处读它（两张创建表单的成员选择器，issue 页的 Assignee 行）。
5. "这一行是不是我"取的是 hub 会话指向的那个成员（`TeamHubStore.currentMemberID`）。那是"这个会话属于哪个成员"，
   不是"这台手机上是哪个账号"，两者恰恰在 hub 会话由别的入口开成别人的成员时分叉。界面把这个假设说成了事实：`(you)`。

## Decision

### 1. `TeamPeopleRow`：People 一节的行模型

新增 [TeamPeopleRow.swift](../../../../ios/Sources/RemoteKit/TeamHub/TeamPeopleRow.swift)。值进、行出，与 `RosterRow` 同一个位置同一个形状：

- `handle` 只在真有句柄时是值。hub 的 `github_username` trim 后为空即 `nil`，视图 `if let` 才画那一行，
  于是 `""` 与 `"  "` 两种空都不再留下一个 `@`。
- 自己那一行按 Whale 账号命名：`AccountUser.displayName` → 邮箱本地部分（`octocat@example.com` 读作 `octocat`）→ hub 的
  `display_name`。Apple 只在首次授权时给名字，地址是那之后的常规答案；私密中继地址同样算一个答案，它是真实信箱，只是不是本人的。
- 别人仍用 hub 的 `display_name` + handle：他们的身份只存在于 hub。hub 的 `display_name` 为空时退到 handle，
  一行都不会画成没有名字的空行——这一条和孤立 `@` 是同一型缺陷的另一半。

### 2. 头像

`avatarURL` 仍是 hub 的 `avatar_url`，没有时由 [TeamAvatar](../../../../ios/App/WorkCardRow.swift) 的首字母圆兜底。账号服务不存照片
（§4 的 user 只有 id、地址、显示名、创建时间），所以账号对头像的贡献是它给出的那个首字母——而首字母随 `row.name` 走，
账号改名字后圆圈里的字母跟着改。

### 3. "是不是我"由 `account_user_id` 认定，不再由会话假定

team-hub 的成员序列化早已带 `account_user_id`（team-hub 提交 `8ea489c89`，`PROTOCOL.md` §3）：已绑定的成员是字符串，未绑定是**显式 `null`**。
[TeamHubWire.swift](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubWire.swift) 的 `TeamMember` 现在读它（`String?`：`null` 与旧 hub 缺这个键都解成 `nil`），
[TeamPeopleRow](../../../../ios/Sources/RemoteKit/TeamHub/TeamPeopleRow.swift) 的 `isMe` 只做一个比较：`member.accountUserID == AccountUser.id`。

三个后果，都是刻意的：

- `TeamPeopleRow.rows(members:account:)` 的 `meID` 参数删掉了。hub 会话指向哪个成员，不再参与"我是谁"的回答。
- 未绑定（`null`）与绑给别人的成员在这里是同一个答案：不是这台手机的人。`(you)` 与账号命名都不出现，这一行按 hub 的名字与句柄显示。
- 连接面板那一行（`TeamPeopleRow.signedIn`）走同一个比较。id 对不上时它就是"这个会话属于的成员"，按 hub 的名字显示，
  而不是拿另一张脸的名字去称呼他。

### 4. 对不上时说一句能行动的话

[TeamInboxView.swift](../../../../ios/App/Team/TeamInboxView.swift) 的 People 一节：账号会话在、而这一队里没有任何一行的 `account_user_id`
等于它时，节脚多一句 `No member here is bound to your Whale account. Ask an admin to bind it.`（`DSListFooter`，
`accessibilityIdentifier` 为 `team-people-binding`）。没有 `(you)` 本身已经报告了"有东西不对"，它说不出的是"这不是刷新能解决的"。
没有账号会话时（DEBUG fixture、GitHub 入口）不画这句：一句关于没人登录的账号的话是没有依据的断言。

### 5. 两处孤立的 `@` 归并到同一份规则

- [TeamIssueDetailView.swift](../../../../ios/App/Team/TeamIssueDetailView.swift) 的提及按钮：只给 `handle(of:)` 有答案的成员画按钮
  （§7 的提及靠 `github_username` 解析，没句柄就没东西可插），按钮标题用 `label(of:)`，插进草稿的仍是 `@` + 句柄。
- `TeamMember.label` 保留（三处读它，删不得），内容改为 `TeamPeopleRow.label(of: self)`：
  名字 + 仅在真有句柄时追加 ` (@handle)`；`display_name` 为空而行名已退到句柄时不重复拼一次。
  规则只写一份，选择器与 People 列表因此不会各说各的。

### 6. 测试

[TeamPeopleRowTests.swift](../../../../ios/Tests/RemoteKitTests/TeamPeopleRowTests.swift) 共 20 条：原有 13 条一条未删、断言未改
（其中五条的成员 fixture 补了 `account_user_id`——它们断言的正是"自己那一行"，而现在"自己"要有 id 才成立），
新增 7 条：id 相等才算 `(you)`；绑给别人时不是 `(you)` 且列表说"没人绑给你"；未绑定按普通成员显示；
连接面板在 id 不一致时保留 hub 的名字；空句柄在线性文案里不出现 `@`（`label(of:)`、提及按钮的开关、wire 的 `label` 同一答案）；
有句柄时只拼一次、无名成员只读句柄；`account_user_id` 的三种线形状（字符串、显式 `null`、旧 hub 缺键）都解成预期值。
成员与账号都是值，不起网络。

## Alternatives considered

- **B：只在视图里加一句 `if !member.githubUsername.isEmpty`**。改动最小，但两条规则（空行不画、自己由账号命名）都要写在视图里，
  测试只能靠 UI 用例覆盖，而这一页的 UI 用例要真机起 App。行模型是这一页已有的写法，落选。
- **C：把账号名的解析挂到 `AccountStore` 上做成一个计算属性**。落选：设置页的 `primaryName` 在两种兜底之后还有一句 "Signed in"，
  那是给一张资料卡用的；People 行需要的兜底是 hub 的 `display_name`。合成一处，两种兜底会互相污染。
- **D：自己那一行只在账号名缺失时才改用账号**。落选：hub 给的 `Owner` 恰恰不是这个人的名字，这正是要改掉的观感。
- **E：头像改用账号首字母，丢掉 hub 的人像**（把"以账号为准"读到底）。落选：账号服务没有照片，hub 的 `avatar_url` 是这一行唯一的真实人像，
  用一个字母换掉它并不可逆地更差；账号若将来给人像，`avatarURL` 是唯一要改的那一格。
- **F：保留 `meID` 作为第二条"我是谁"的证据，与 `account_user_id` 取或**。落选：或运算等于把两个问题合成一个——会话属于谁、
  手机上是哪个账号——并让"对不上"这个状态永远不出现，而那正是这次要显示的。取与更糟：两个来源同时缺失时一行 `(you)` 也画不出来，
  却没有任何一句话解释为什么。
- **G：把提示做成 `DSBanner`**。落选：banner 的两档是"一个操作失败了"与"先做一件事再回来"，People 一节这句话是这一节自己的注解，
  节脚本来就是放它的位置，也不抢列表的视觉层级。
- **H：删掉 `TeamMember.label`**（上一条记录的设想，前提是"全仓无人读"）。前提不成立：三张表单读它。
  真删就是把两处 `@` 换成一个编译错误，落选；改为让 `label` 转调行模型的规则。

## Consequences

- People 里自己那一行不再出现孤立的 `@`，名字取自 Whale 账号，`(you)` 只在 `account_user_id` 与本机账号 id 相等时出现。
  本次真机截图（`docs/evidence/2026-10-30-team-people-account-id.png`）里
  `mem_owner` 已绑在本机账号上：一行 `1090093659 (you)` 加 `Admin` 徽章，句柄行不画，节脚那句提示也不出现——
  反过来，若这个字段没被读到，这一行就不会有 `(you)`、提示会出现，所以这一张图同时证明了字段在解码、比较在生效。
- "账号与 hub 成员之间没有同一性证明"这个旧账还清了：上一条记录接受的那个洞（会话由 GitHub 入口开成别人的成员时，
  People 行会显示账号的名字）现在由 id 比较关掉。剩下的洞是时间：旧 hub（早于 `8ea489c89`）不发这个字段，
  于是每一行都读成未绑定，界面会显示"没人绑给你"。App 与 hub 一起发版，这个窗口按一次部署算，接受。
- `TeamHubStore.currentMemberID` 已删除（`c68531a`，与这条记录同批收掉）。它当初是"这个会话属于谁"的便利访问器，
  而那个问题现在只由 `account_user_id` 与本机账号 id 的比较回答：留着它等于给"我是谁"留第二条证据，而这一轮修的正是
  "两个问题不能合成一个"。
- 连接面板（[TeamSignInView.swift](../../../../ios/App/Team/TeamSignInView.swift) 的已登录行）没有改代码：它经 `TeamPeopleRow.signedIn` 出这一行，
  `isMe` 的规则一换，它在 id 不一致时自动改成说 hub 的名字。面板本身没有新的提示——那一节说的是"这个会话属于谁"，
  而不是"列表里没有你"，后者的话在 People 一节里。
