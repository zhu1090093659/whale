# Agent Note: 会话的创建入口、行菜单，以及栏面改成两行名字

Status: implemented

## Problem

名册能列出 831 个会话，却没法从手机上多出一个：`session.create` 早就在线路上，只是这一屏没有入口。第一版用
最省事的样子补上了它——右上角一个 `+`，点一下发一个空请求，宿主建一个会话，手机推门进去。宝宝随后否掉了这个
交互：桌面版新建会话是**先选工作区、再选 agent 预设**，手机上不能少这两步。

这件事卡在协议上。宿主 `session.create` 只认四个键，而且 **`workspaceId` 与 `cwd` 互斥**：给工作区 id 时由宿主
自己解析成路径，两个都给就是同一件事的两个答案。手机此前一个工作区 id 都拿不到——`session.list` 只带 `cwd`，
桥上没有任何工作区通道。所以协议追加了 §25：只读的 `workspace.list`（注册表 + 全局的归档集与置顶集）、五个
会话写方法、两个能力名，`hello` 的回复 minor 提到 14。同一批里还有另一半动机：桌面版对一场会话有五个动作
（置顶 / 重命名 / 分叉 / 归档 / 复制 Session ID），手机长按一行也要有。

而打开一个会话之后，栏面仍然说不清它是谁——第一轮改造（[2026-10-18](2026-10-18-ios-session-header-and-background-jobs.md)）
把名字封顶在页宽的 55%、尾部截断，把 `session.titles` 里拿到的名字直接当标题；名字为空时退到 workspace，再退到
id 的尾巴。于是栏面在两种状态之间没有中间态：有名时是一行名字，无名时是一串灰扑扑的 uuid 尾巴加一行完整 id。

名字为空并不是“宿主没有名字”这么简单。`session.titles` **只给宿主进程里活着的会话回名字**，其余 id 一律回
`""`。名册预取扫过 50 个 id 时绝大多数会话并没有活着，所以它们带着空答案回来；而 `pageTitles` 的规矩是
**发包前就把 id 记进 `titlesAsked`**（滚动不能变成重试循环，这条规矩本身是对的），于是这些 id 再也不会被问第二次。
打开一个会话会让它在宿主侧活过来（`session.snapshot` 就是订阅），可打开之后补问的那一步被同一个记忆挡住了：

```swift
if titles[sessionID] == nil, !titlesAsked.contains(sessionID) {
  await pageTitles([sessionID], appearedAt: 0)
}
```

实测的那一场（`session-0eef04a9-b482-4785-bf59-47175a5ece99`，cwd `/Users/zcl/remote/local1`，宿主回
`利弗莫尔故事视频分享`）就是这样：名册问过一次、回空，打开之后永远补不上，栏面只能掉到 `local1` 或 id 尾巴。

## Decision

- **`+` 打开一张表单，不再直接建会话。** 表单是 `DSSheetScaffold` + 一条内容轨：工作区行、预设行、整轨宽的
  `Create`；失败留在 sheet 里用 `DSBanner(kind: .failure)` 印宿主的原话，成功后 `dismiss()` 再由视图 `path.append(id)`。
  默认值取上次的选择（`@AppStorage`），首次进入取名册里最近更新的那场会话的目录，预设取注册表的 `isDefault`；
  registry 里的 broken 预设画成禁用并显示宿主的原因，拿不到预设就一行说明并只发工作区。
- **主操作固定在 sheet 底部，不进滚动区。** 16 个工作区加 9 个预设把 `Create` 推到两屏以下，长表单的唯一收尾
  动作本来就不该在那里；另有一条实测：`2026-10-21` 在滚动区里，这个按钮的无障碍框与它在玻璃上的位置最大相差
  ~160pt（截图 577pt / 无障碍树 737.7pt），照着无障碍框点击会落到下方的说明文字上，一次 `session.create` 都
  没发出去。挂成 `.safeAreaInset(edge: .bottom)` 之后两者是同一点，左右仍走 `DS.Metric.contentInset`，与内容轨
  同一条前缘。
- **`+` 本身仍然由公告决定在不在**：宿主 `hello` 没公告 `agents.v1` 时控件**缺席**（那个宿主对 `session.create`
  只会回 `unknown-method`，禁用态是在承诺一个不会到来的能力）；链接不在线、或在线但没配对时**禁用**并由
  `accessibilityHint` 说明是哪一条挡住它。防双击的语义从按钮搬到 sheet 内的 `Create`：请求在飞时它自己禁用。
- **请求形状是双模的，两个键永不同时出现。** 公告了 `workspace.v1` 就发 `{workspaceId, agentPreset?}`（真绑定）；
  没公告就退回 `{cwd, agentPreset?}`，并在 sheet 里如实写一行“这台宿主不能列工作区，会话只运行在这个目录、
  不会挂到工作区”；两者都没有就只发预设，连预设都没有就是一个空对象——§17.1 允许的最短请求。这条规则住在
  `SessionStore.createRequest(workspaceID:cwd:presetID:)` 一个纯函数里，三个形状逐字可断言。
- **行菜单的五项，出现与否是数据不是样式。** `RosterRowMenu.items(capabilities:pinnedSessionIDs:sessionID:isRunning:)`
  是纯函数：置顶/重命名/归档要 `session.admin.v1`，缺了就**隐藏**（不是禁用）；分叉走既有的 `session.fork.v1`；
  复制 Session ID 纯客户端，永远在。置顶还多要一样东西——`workspace.list` 的 `pinnedSessionIds`：没有那份集合就
  不知道该画 Pin 还是 Unpin，没有状态的开关等于撒谎，所以整行隐藏。置顶项的顺序就是桌面版那一列的顺序：
  置顶 / 重命名 / 分叉 / 归档 / 复制。
  既然 Pin 行要读那份集合，**名册屏就在读名册的同一条边上一起读 `workspace.list`**（`loadRoster()` 里紧跟
  `refreshSessions()`）：不然集合要等到有人打开创建 sheet 才会被读回，名册页上的菜单就永远少一行。实测确实
  如此——第一轮跑测 `pin false, rename true, archive true`，补上这条读之后变成三项齐全。
- **置顶只改变组内顺序，不跨组。** §25.1 的置顶是全局集合，但名册是按工作区分组读的；排序在 `Roster.ordered`
  里做一次，整张列表先置顶、后其余，于是每个分组里置顶的自然排在最前。置顶行之间按宿主 `pinnedSessionIds` 的顺序
  （最近 pin 的在前）；其余仍按本地拖拽顺序（`manualOrder`），手动序里没有的按最近更新时间。集合里出现名册没有的
  id 什么也不改（§16 允许宿主带来看不到的会话），重复的 id 只认第一次出现的位置。
- **重命名是一张自己的 sheet**：一个 `TextField` + 整轨宽主按钮，空串与纯空白禁用提交；成功后把宿主回的 `title`
  写进 `titles[sessionID]`（栏面与名册行同时生效），失败留在 sheet 里显示宿主原话。
- **分叉从行出发，不打开父会话。** `startTopicThread` 分叉的是“打开的那一场”，因为那是它页面上的东西；行不是
  那个页面，所以新增 `forkSession(_:atSeq:summary:)`：同一个 `session.fork` 帧、同一本 ledger、同一个 parent，
  但不动 `selectedSessionID`；调用方随后刷新名册并 push 子会话。
- **归档是 destructive 的确认，跑着的会话多一句。** `confirmationDialog` 的文案按 `isRunning` 分两种：正在跑就
  说会先停掉这次运行，确认后发 `{sessionId, stopActivity: true}`；否则不带这个键（§25.4 把“缺席”定义为不碰在跑的
  活）。成功后**本地先删**该行与它的 pin（归档在同一次宿主写里丢 pin），再重读 `session.list` 与 `workspace.list`。
- **复制 Session ID 是纯客户端的**：`UIPasteboard` 写入整条 id，落地的反馈用本仓既有的触感（`BoardHaptics`）加
  一条可关闭的 `DSBanner(kind: .notice)`，不新造 toast。
- **栏面回到两行，都不画 id。** 第一行 workspace 短名（`Roster.workspaceShortName`，`l4`、三级墨色），第二行名字
  （`l1Title`、`lineLimit(1)`、尾截断）；名字为空时第二行是 `Untitled session`（`SessionHeader.name`）。
  workspace 未知时**第一行根本不画**——刚创建的会话可能还不在名册里，留一个空行等于说“这里有东西”。
  `accessibilityLabel` 仍然是“名字, session <id>”，id 从像素里退到耳朵里，状态 sheet 不动。
- **左对齐靠填满槽位，不靠算宽度。** 块本身用 `.frame(maxWidth: .infinity, alignment: .leading)`：栏给多少就用
  多少，第一行第一个字落在槽位的前缘，不再是被封顶的盒子居中。`titleCap` 随之删除——它算的是“页宽减两簇”，
  而实测（2026-10-21 截图，1206×2622，402pt）名字槽位只有 ~122pt：`principal` 的可用宽是**页宽减两倍较宽的那
  一簇**，这一栏右簇是三枚 44pt（线程、菜单、chrome 的链接标记）加返回键，算不出 226pt。
- **名字补问走一条单 id 的路径，绕开 `titlesAsked`，但不改它的规则。** `askTitle(for:after:)` 只问一个 id、
  只发一帧、写进 `titles` 的条件仍然是非空，日志沿用 `session.titles -> asked n, named n, answered n in Xms`
  再加一个 `reask=open|turn-end` 的尾巴。调用点只有两个：`open(sessionID:)` 在 `loadSnapshot` **之后**
  （这时宿主才把会话当活的），以及 `turnEnd` 落定处（宿主是会话跑完之后才起名字的）。每回合最多一次：
  `titleReaskedAtTurnEnd` 记住这一回合已经问过的会话，两次 `turn-end` 只发一帧；开新回合、或打开另一个会话时
  清空，让下一回合重新有一次机会。名册分页预取那条“发包前记账、只问一次”一字未改。
- **会话 id 永远不进 `titles`。** 空答案与“没有名字”对视图仍然是同一个状态，栏面的空态是 `Untitled session`，
  不是 id 的任何截法。

- **名册行的名字多了第二个来源，行上不再画 id（§26）。** 优先级是 `session.titles` 的活缓存（改名即时刷新）→
  行内 `title`（宿主从投影缓存填，冷会话也有）→ 工作区短名 → `Untitled session`，四条都在 `Roster.label` 一个函数
  里；`hasName` 只认前两条，缩进字形、字体与截断方式都读它，所以一行不会在一处当散文画、在另一处当机器字符串画。
  id 从行上彻底消失（第二行的 id 尾巴与等宽正文那一档一起删掉），**逐字留在朗读标签里**。§2 那句"title 恒为空串"
  因此过期，记录在这里而不是回去改 `docs/`。
- **running 徽章成了独立的一列，右对齐。** 它原先跟在时间戳后面，于是有徽章的行的徽章左缘各贴各的时间；现在行尾是
  两条固定列（徽章、chevron），文本列让位，所有徽章右缘落在同一个 x。徽章槽在**不 running 时也占位**（只有透明度与
  缩放变化），否则一次 running 的起落会让名字重新截断一次；宽度取徽章自己的测量值而不是常数，因为"足够安全"的常数
  会在无障碍字号下裁掉 "running"。

- **成功后的关闭与跳转只有一个主人（`sheet(item:onDismiss:)`）。** 子视图成功后只把 id 交给父视图并存进
  `createdSessionID`，然后由父视图把 item 置空让 sheet 收起；父视图在 `onDismiss` 里 `path.append(id)` 并清空。
  原先是子视图 `dismiss()` 之后立刻 `onCreated(id)` → 父视图同回合 `path.append`，那一步跑在收起动画里，会被吞掉，
  表现就是"点了 Create 什么都没发生"。另有一条同样让人以为没生效的原因：新建的空会话默认被 'Hide blank sessions'
  过滤掉，所以即便建成功名册上也看不到那一行——跳转因此不依赖名册，直接推进会话页。失败路径不变：留在 sheet 里用
  `DSBanner` 印宿主原话，不关。
- **图标-only 按钮的字形在它的方格里居中。** `DSActionButton.face` 的 `.frame(...alignment:)` 原先写死 `leading`，
  于是 19pt 的字形贴在 48pt 方格的左缘；改成 `iconOnly ? .center : .leading`，一次修好 Send 与 Stop，文字按钮仍左缘对齐。
  （L2：同一个组件一种契约，不给单个调用点打补丁。）
- **创建 sheet 的选中标记改成实心点。** 图标库只有空心描边一种圆，选中只换颜色太弱；现在选中是 `Circle().fill(accent)`
  加同色描边，未选是空心三级墨色描边，两种状态占同一个方格、同一条光学基线，所以换选不会让旁边的两行文字跳动。

## Alternatives considered

**保留“一次点击直建”，另开一个“高级…”入口选工作区和预设。** 被否：那是两个入口一条路径，而选工作区是桌面版的
默认行为，不是可选的进阶动作；多一个入口只会让“会话建在哪”变成一个事后才发现的问题。

**缺 `workspace.v1` 时把工作区行画成禁用并解释。** 被否：和 `+` 的同一条理由——这台宿主根本没有工作区通道，
禁用暗示“以后会可用”，而它不会；退回 `cwd` 是一条能用的路径，不是一条坏掉的路径。

**菜单缺 `session.admin.v1` 时画三个禁用项。** 被否：同上。菜单是“这台宿主现在能做什么”的清单，不是能力清单
的缺口表。

**置顶排到整张列表最前（跨工作区）。** 被否：列表按工作区分组读，把一个组的行提到别的组前面等于把分组拆散；
“组内置顶在前”与“全局置顶集合”两条同时成立，且与桌面版的分组读法一致。

**归档不确认，或只对“正在跑”的会话确认。** 被否：宿主侧可逆的是归档本身，不可逆的是 `stopActivity` 掐掉的那
一次运行；两者都在同一个按钮后面，所以每一次都要问，只是问法不同。

**改名先写本地、失败再回滚。** 被否：宿主回的 `title` 才是权威（它可能 trim 或规范化），乐观写会让失败时先闪
一下新名字再弹回去。

**给 pin / archive 新增一个推送主题。** 被否：见 Consequences——一个新主题就是一条订阅生命周期，还要与
`session.list`、`workspace.list` 两份快照对账，而这一轮的动作全部由手机自己发起。

**把 `titlesAsked` 在打开会话时清掉，让 `pageTitles` 再问一次。** 被否：那是把“每 id 一次”的全局记忆改成“每
事件一次”的局部记忆，而滚动路径也读这个集合——清一次就等于给滚动开一次重试的口子。单 id 的补问路径把两件事
分开：预取的记录只约束预取。

**打开会话时无条件 `pageTitles([id])`，接受它被记账。** 被否：这条路径会被记进 `titlesAsked`，于是一个名字
在打开时没拿到、后来才有的会话，再也没有任何路径问它第二次——正是这次要修的那个缺陷换了个入口。

**只补问一次，不做回合结束时的那一次。** 被否：宿主是会话跑完才命名的，一次打开就够的假设在实测里不成立
（那一场打开时就已经有名字了，但空会话不是）。代价是一个回合最多一帧，可以接受。

**名字为空时继续退到 workspace、再退到 id 尾巴。** 被否：这正是被取代的那一半——workspace 已经单独占第一行，
再让它当名字等于把同一句话说两遍；id 尾巴不是名字，用户读不出也记不住。

**把 `navigationTitle` 清空，指望 `principal` 拿到更宽的槽位。** 实测否掉（2026-10-21）：同名同布局，名字仍然
在第 7 个字截断。槽位宽由两侧簇决定，与平台标题标签无关，所以标题保持原样，供下一屏的返回按钮使用。

**把栏面改成大标题（`.large`），让名字在内容区拿到整页宽。** 被否：那是把标题从栏里挪到内容里，等于在
[2026-10-18](2026-10-18-ios-session-header-and-background-jobs.md) 已经收掉的“两行两个答案”上再开一次口子；
而且大标题会挤走上方的两枚控件。

## Consequences

- **§25 不推事件，所以每一次写之后是客户端自己重读。** 改名没有 cordis 事件（宿主只 append 一条
  `session/title` 日志），pin / archive 只有 `domain/changed` 而本轮不新增主题。代价写在这里：改名写本地
  `titles`；pin / unarchive 重读 `workspace.list`；archive 立刻本地删行再重读两份。**桌面端的改动要等手机下一次
  刷新才看得见**，这条是本轮明确接受的代价，不是疏漏。
- **置顶把顺序交给了宿主**：`pinnedSessionIds` 是“最近 pin 的在前”，客户端不改写这个顺序，只把它当作分组内的
  第一梯队；手动拖拽仍然只影响非置顶的行。
- **归档一次丢两样**：宿主在同一次写里丢掉 pin，所以本地也同时删行与删 pin，不等重读。
- **栏面第二行在真机上仍会截断**：`利弗莫尔故事视频分享` 显示为 `利弗莫尔故事视…`（截图 2026-10-21，
  1206×2622）。槽位 ~122pt 是栏的算术（页宽减两倍较宽的那一簇），不是这次可以调的数字；名字全文仍在
  `accessibilityLabel` 里。要让整名可见，得动右簇的三枚控件（F2 的决定），不在这次范围里。
- **栏面不再画 id，也不再画那颗状态点。** 状态点原本挂在 id 那一行；共享 chrome 的链接标记就在同一条栏的右簇上，
  带着同一个 role 与同一个 syncing 状态，所以同屏两颗点是一件事画了两遍。链接状态仍在栏上，只是回到一处。
- **“running”徽章挪到第一行**，贴在 workspace 短名右边：它是会话的状态，不是名字的一部分；名字行因此保住整行
  宽度。名字为空、又没在跑时第一行整行不存在。
- **`createSession()` 现在自己读一次名册**（成功之后、返回之前）。它多花一帧 `session.list`；换来的是调用方
  拿到 id 时列表已经有那一行（当名册没有隐藏它时）。
- **三个 seam 进了 `SessionStore.init`**：`SessionCreateTransport`、`SessionTitlesTransport`，以及这一轮的
  `SessionWorkspacesTransport` 与 `SessionAdminTransport`。App 只填 `BridgeClient`，线路一字未改；它们让
  “没公告就一帧不发”“补问确实发了第二帧”“五种 payload 逐字如此”都可断言。
- **`clientCapabilities` 多了两个名字**（`workspace.v1` / `session.admin.v1`），而那条数组在 9 个测试里是逐字
  断言的：槽位算术（`dropLast(n)`）与整串字面量都跟着改了。这是线路声明与测试同一份事实的代价。
- **长按与拖拽不抢手势**：`.onMove` 在非编辑态不安装拖拽交互，所以长按时没有任何东西与它竞争；编辑态里手柄
  出现，长按交给平台的拖拽——和 UIKit 里任何可重排列表的次序一样。菜单因此无条件挂在行上，不按编辑态分支。
- **在线验证到哪一步**（2026-10-21 宿主重启后：`hello` 回 `minor 14`，公告 `workspace.v1` 与
  `session.admin.v1`）：
  - 行菜单在真机上五项齐全（Pin / Rename… / Fork into a new session / Archive… / Copy Session ID），
    正在跑的会话那一行的归档写作 `Archive… (stops this run)`。
  - `session.pin` / `session.unpin` 端到端跑通：设备日志 `SEND … m=session.pin` → `ACTION session.pin` →
    `workspace.list -> 9 workspace(s), 1 pinned`，名册那一行随即浮到首行；unpin 后同一行退回原位、集合回到
    `0 pinned`。这是本轮唯一动过宿主状态的写，且已经复位。
  - 创建 sheet 在完整能力态下列出 registry 的 9 个工作区（`cwd` 那条降级说明消失），预设 9 个、
    `梁神模式` 默认选中。
  - **未验证**：`Create` 那一步。XCUITest 在这个长表单里点不到按钮——同一时刻截图里按钮画在 ~577pt，
    无障碍树却报 737.7pt（差 ~160pt），点击因此落在按钮下方的说明文字上；设备日志里没有 `session.create`
    帧（也没有失败横幅），说明请求根本没发。这是测试工具与长滚动 sheet 的坐标错位，不是能力门：同一份用例
    点 `+`、点菜单项、点 Pin / Unpin 都正常。改名与归档两个写因此也没有在真机上点过。
