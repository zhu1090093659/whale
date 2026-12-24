# Agent Note: 一张实况卡排多行，容量从三张降到一张

Status: implemented

## Problem

实况卡一直是"一个会话一张"：一张卡的名字、说法、计时都只属于一个回合，能同时看见几个回合靠的是**多张卡**。[three-live-cards](2026-10-21-three-live-cards-and-the-running-list.md) 把上限抬到三张，解决了"等回答的会话可能一张卡都没有"，但也把锁屏变成了三份重复的版式：三张卡各带一个 38pt 头像、各带一段标题行，而它们说的是同一件事——"现在有几个回合在跑"。

一张卡里排多行要同时解决四件事：

1. **线上的事实从哪里来。** 只有桥一次看得见整个集合（它本来就是算 `content-state` 并发 APNs 的那一侧），而本仓只有协议文档与客户端。所以这一轮必须先在协议里给 `content-state` 加一个**可选**键，并且客户端在桥不送它的时候仍然读得出"一张卡 + 至少那一行"——桥侧跟进是另一个变更，客户端不能等它。
2. **一张卡的头是什么。** 一张卡一旦代表一组会话，就没有唯一的"会话名"可以当头条：名字要下沉到行里，头部只剩"几个在跑"，而"几个在跑"此前是右槽的计数。
3. **旧卡还剩什么。** [live-activity-states-not-content](2026-10-21-live-activity-states-not-content.md) 立过的规矩是宁可显得慢、不可显得假。行里的"正在跑"也是一句声明，卡一旧就必须还回去。
4. **三张变一张之后驱动还成不成立。** 容量只门控"开卡"这条纪律不能变：一张卡已经在屏上时，任何更该被看见的回合都不许把它顶掉。

## Decision

**一、协议追加 §30，不动 §29 一个字。** [protocol-v1](../../../../docs/protocol-v1.md) 新增 `## 30. 实况卡一张多行`：`hello.r.minor` 由 **17** 提到 **18**，不新增方法、能力名、主题与错误码。`content-state` 只追加一个可选键 `rows: [{name, status, phase}]`，每项三个非空字符串，`phase` 取 §29.3 已有的四个值，上限 3 项、超出按顺序丢弃。三条语义写进文档：① `rows` 是"这一张卡里要排的几个会话"，不是账本、不落盘（沿用 §29.1）；② 缺省或为空时客户端按 §29.3 既有单会话字段**合成一行**（`name` = 卡所属会话的显示名、`status` = `statusLine`、`phase` = `phase`）；③ 只带名字、状态行与 phase，§29.5 逐字不变（仍然没有消息、回答、思考、工具输出、路径、问题正文）。兼容段照 §29.6 的三档写：新桥+老客户端忽略未知键、老桥+新客户端走合成行、未配置 APNs 时整条 `content-state` 不出现也走合成行。§30.4 另记客户端宽容解码：缺键/非数组/未知 phase 各自只丢该行或该键，不丢卡。

**一之补：§30 与桥侧实现（`dsh-web` `38412f8c`）逐条对齐，语义以桥侧落地的那一版为准，写进正文而不是靠桥侧自觉。**

- **名字只摘路径组，不摘一切括号。** `rows[].name` 与手机侧 `SessionActivityDisplayName` **同源**：反复摘掉尾部「内容含 `/` 或反斜杠、或内容为空」的括号组，压连续空白，去尾边悬挂标点；`Ship (main)` 这种旁注括号**保留**（它不是路径，摘它等于替宿主编名字）。桥侧上限 **48 个字形簇**，手机侧渲染时仍会再过一次同一条规则（幂等），并按自己的显示名预算再截（当前 20 簇 + `…`）——一套规则、两处上限，窄的那一处在屏幕上。
- **`rows` 只放还在等的、还在跑的。** 行上的 `phase` 只出现 `waitingForAnswer` 与 `running`；`failed` / `ended` 由**卡片自己的** `phase` 承担，桥不产生终态行（同一件事别在两处说）。类型仍保留四个值，是为了与 §29.3 的枚举逐字一致。
- **`rows` 键常在，可能是 `[]`。** 宿主从未给过标题的会话不产生行（桥不替宿主编名字），于是键在、数组空；"缺席与空数组合义相同"只是给客户端的容错，不是桥可以不写它的许可。客户端照旧合成一行。
- **排序写死在正文里**：先 `waitingForAnswer`（按提问到达顺序），再 `running`（`updatedAt` 倒序、会话 id 升序 tiebreak），取前 3、尾部丢弃。§29.3 的 `relevance-score` 仍然是整张卡的位置，不是行内位置。
- **去重判据含 `rows`**：§29.4 的"相同不重发"比较除 `asOf` 外的全部键，行换了就是说法变了。
- **状态行只许四个英文词。** `statusLine` 与 `rows[].status` 都只能取 `Running` / `Waiting for your answer` / `Stopped` / `Turn finished`（对应 `running` / `waitingForAnswer` / `failed` / `ended`）；桥若发中文即**违约**（真机样例里桥曾发 `正在执行` / `有待回答的问题`，已打回）。客户端这一侧的防御做成可测行为：`SessionActivityState.phraseTable` 是这四个词，`cardRows` 里 `drawnStatus(_:phase:)` 遇到表外的值（含空串）**不照抄**，按该行 `phase` 换成表里那一句；**合成行也走同一条校验**——老桥的 `statusLine` 正是最容易带外文的那一格。代价是行里只说这四个词：`Running tests` 这种"更具体"的状态不会上卡，卡面从"这一行在做什么"收窄成"这一行处于哪一相"。

**二、模型：线上的行与画的行分开。** [SessionActivity.swift](../../../../ios/Sources/RemoteKit/SessionActivity.swift) 两件事：

- `SessionActivityRow`（`name` / `status` / `phase`）是**线上的字**，严格解码、`name` 空白即不是一行；数组走一个 `WireRow` 包装逐项 `try?`，于是"一行读不出来"的代价只是那一行（§29.6 不让整张卡消失）。`SessionActivityState.rows` 缺省 `[]`，`rows` 键不是数组也当没有，解码与内存构造都按 `SessionActivity.rowLimit`（= **3**，与 `optionLabelLimit` 同级）截断。
- `SessionActivityCardRow` 是**画的行**：名字已过 `SessionActivityDisplayName.display(_:workspaceShort:)`（卡面的唯一命名规则，行不能比头条更爱印路径），状态过四词表校验（表外不照抄、按 phase 换成表里那句），并额外带 `questionHeader` / `optionLabels` 两格——问题块挂在行上，不挂在卡上（见四）。
- `SessionActivityState.cardRows(attributes:isStale:)` 是这两者之间唯一的转换：rows 非空就按桥的顺序映射；为空就合成一行（`attributes.displayName` / `claimLine` / 自己的 `phase`）；`isStale` 时**只留名字、状态清空**。`isStale` 做成参数而不是让调用方事后改，是为了让"旧卡不留声明"只写在一处。
- `saysTheSame` 把 `rows` 算进去：§29.3 去重比较除 `asOf` 外的全部键，`rows` 现在是其中之一，行一变卡面就变了。

**三、容量一张，顺序与门控分开。** `SessionActivity.cardCapacity` 由 3 改成 **1**。`selection(from:)` 去掉 `capacity` 参数，返回**不截断的优先级全序列**（等回答的按宿主到达顺序在前，其余在跑会话按最近更新）；`starting(from:existing:capacity:)` 仍然只有"开"的输出、没有"收"的输出，它拿 `capacity - existing.count` 当余量、按顺序取前几个——容量为 1 时它最多返回一个 id。这样"该看见谁"和"现在能不能开"回到两个函数，各说一件事；卡里的行由桥决定，驱动不从名册自己造行（否则同一张卡会有两套"说的是哪几个会话"）。

**三之补：行的顺序有两种来源，客户端只负责其中一种。**

- **wire rows：原样排，客户端绝不重排。** 排序是桥的责任（§30.2 写死：先 waiting 按提问到达，再 running 按 `updatedAt` 倒序 + id 升序）。`cardRows` 只做 `prefix(rowLimit)`，一个 `sort` 都没有；客户端再排一次就是第二套顺序规则，卡面会与桥对自己那张卡的说法不一致。
- **合成行（rows 缺省/为空）：跟着 `selection` 走。** 合成仍只产生**一行**（§30.3 第 2 条：老桥只有一个 `content-state` 作证），所以"与 `selection` 同序"落在"这一行必须是 `selection` 的第一个会话"上：构造一个更新的 running 与一个更旧的 waiting，`selection` / `starting` 都先给 waiting，合成行就是 waiting，不是更新鲜的那一个。若以后合成改成多行，顺序就该是 `selection` 的前 N 个。

**四、锁屏卡重新排版：头部计数、下面一列行。** [SessionActivityLockCard.swift](../../../../ios/Sources/RemoteKit/SessionActivityLockCard.swift) 与 [SessionActivityFaceViews.swift](../../../../ios/Sources/RemoteKit/SessionActivityFaceViews.swift)：

- **头部**：头像（38pt 圆角方，`SessionActivityCardBadge` 不变）＋ 计数行 ＋ 右上计时。计数行 = `3 running`，有等待时 `3 running · 1 waiting`：running 数来自 `state.runningCount`（§29.3 的键，仍由桥给），waiting 数来自这一张卡的行 phase，并以卡自己的 `phase` 作下限（桥的行没点名这个会话时，头也不能说没人等）。等待态只加 semibold，不加字号。
- **行**：最多 3 行，每行「名字 13 semibold + 状态 11 secondary」，行内 2pt、行间 6pt，整列缩进到头像右侧那条中线（沿用原来的列结构：外层 `HStack(alignment: .top)` 让计时留在右上，内层 `HStack(alignment: .center)` 让头像骑在列的垂直中线上——上一轮那条实现原样保留）。
- **计时**：右上角永远是**这一张卡自己那个会话**的计时（它就是 `selection` 的第一个，`attributes.startedAt`）。旧版右槽在 `runningCount >= 2` 时改画计数，这一条撤掉了：计数已经在头部，同一个数字画两处是同一个事实说两遍。
- **旧卡**：计数行换成 `As of …`，行只剩名字，计时撤掉。
- **字号**：这一面只用 {11, 13} 两档（预算仍是 {11, 13, 15}，15 随单会话头条一起离场）。计数行与行名同为 13，靠**颜色与字重**把头部压在行内容之下：头部 secondary、行名 primary semibold。

- **问题块跟着它所属的那一行走**：等回答时，宿主给的问题头行与至多两个选项标签画在**第一条 `waitingForAnswer` 行**里面（行名 → 状态 → 问题头 → 选项，都按行内 2pt），再接下一行的 6pt。第一版把它当整卡的一块排在**所有行之后**，于是两张行的卡上"which branch?"落在写着 `Running` 的那一行下面——相关的东西被推到最远的一段（KFL L4 近邻）。`content-state` 的 `questionHeader` / `optionLabels` 是整卡的键，所以有第二条 waiting 行时**只写第一条**，其余行只写状态：一个问题只有一份，复制会把一行的事说成两个问题。旧卡一块都不留。
- VoiceOver 的整句改由同一份 facts 拼：计数行（`·` 读成逗号）、逐行「名: 状态」，问题与选项在那个行自己的位置上读。听到的和看到的是同一列东西。

**五、驱动只改注释，不改逻辑。** [ActivityDriver.swift](../../../../ios/App/ActivityDriver.swift)：`starting` 仍然只被调用一次、仍然只拿"还活着的卡"（`cardedSessions`）当占位；容量 1 时它天然最多开一张，已有一张就不开第二张，被系统收走的那张不占位所以同一会话能重开，`abandoned` 抑制表让"人已经走开的卡"不自己回来。三张时代的注释（"start up to three cards"、"Three cards at most"）改成一张与"一张卡可以有很多行"。

**六、灵动岛 minimal 改用 APP 图标，取代自绘剪影在该处的用法。** [SessionActivityWidget.swift](../../../../ios/Widgets/SessionActivityWidget.swift) 的 `.minimal` 从 `WhaleMark`（自绘鲸鱼路径）换成 `WhaleBadgeIcon`，尺寸仍走 `SessionActivityIslandMetrics.Minimal.mark`（14pt）。这条是宝宝在真机上看了之后的直接要求：「灵动岛里要 APP 图标，不要自绘剪影」。此前这张脸的四个呈现里只有 minimal 是剪影，compact leading 与 expanded leading 早就是 APP 图标的角色头像，锁屏卡是同一张图的 38pt 圆角方——于是同一张脸上有两个身份。现在四个呈现共用一个图标：**同一张脸上同一个身份，尺寸小到看不清也仍是这个图标，不自绘第二版**。

- 代价写在明处：14pt 在 3x 屏上是 **42 个设备像素**，而那套图最细的一档是 51px 的裁切，缩到 0.82 之后眼睛、发际线、嘴都已经接近色块，脸更接近一个蓝色圆点。这条要求选的是「同一个图标」而不是「最清楚的标记」，接受这个代价；如果以后要 clearer，只能改素材（多出一档 42px 的裁切），不是把剪影请回来。
- [whale-mark](../feature/2026-10-21-whale-mark-drawn-not-symbol.md) 那条记录**不改**（历史）；本条的取代关系只覆盖它在「灵动岛 minimal」这一处的用法。
- 剪影**没有删代码**：`WhaleMark` 仍留在两处与这张卡无关的地方——[WhaleLockWidget.swift](../../../../ios/Widgets/WhaleLockWidget.swift) 首启空白圆的 13pt，与 [WhaleOpenControl.swift](../../../../ios/Widgets/WhaleOpenControl.swift) 控制中心格子的 16pt。它们各自有各自的尺寸理由（13pt 与 16pt 的画布比 14pt 的药丸更窄/更方，且都不是这张卡的呈现），不属于宝宝这一条点名的面。

## Alternatives considered

**保留三张卡，同时给每张卡加 rows。** 落选：那会留下两套表达"这一组会话"的方式——多张卡与一张多行——两者都能表达同一件事，就会有一处不一致；而且锁屏上三份头像与三段头部本身就是被这一轮否掉的那种重复。

**客户端从名册自己造行（桥不送 rows 也能排）。** 落选：这就是两套权威。桥是唯一同时看见整个集合的一侧，客户端造出来的行会与桥后来送来的 rows 打架，而"这一张卡说的是哪几个会话"恰恰是最不该两地各写一份的东西。

**把 rows 拼成一行字（`a · b · c`）。** 落选：名字会在第一个名字的中段被截断，剩下的人连名字都没有；而且这是让标点干结构的活（KFL L4），这一面刚刚才为同一个理由把选项之间的 `·` 换成间距。

**右槽继续"两个以上画计数"。** 落选：头部已经有计数行。同一个数字在卡上出现两次，读者会以为它们不是同一个数。

**头部计数行用 15pt（旧头条的档）。** 落选：15 是这一面上最重的一档，头部会压过它下面真正的行内容——这一轮要看的就是"头部有没有压过行"。

**删掉问题块（等回答时只留一行状态）。** 落选：那是没人要求的**能力删减**。契约描述的是头部与行，没有说问题块要消失；把它留下、放在行下面，是一行代码就能撤掉的决定，删了却不是。

**保留行下面的 "N more running"。** 落选：它与头部的计数行是同一句话的两种说法（"还有几个在跑" vs "一共几个在跑"），而且旧的那句在容量为 1 时几乎永远等于 `runningCount - 1`。

**为 waiting 数新增一个 wire 键（`waitingCount`）。** 落选：能从既有键与行 phase 算出来的数字不该再占一个键的兼容预算（§30.6 记了这条）。

**`rows` 严格解码：一行坏了就丢掉整条 `content-state`。** 落选：直接违反 §29.6 的"卡不许为读不出来的东西消失"。逐项 `try?` 让代价停在那一行。

**行的上限不设（或做成可滚动）。** 落选：锁屏卡不是可滚动视图；第 4 行要么被系统裁掉（读起来像"这个会话没加载出来"），要么把卡撑到不像通知。3 行是"一张卡还能当一张卡"的上限。

**minimal 保留剪影（理由：14pt 下它比头像清楚）。** 落选：清楚不是这一条要的东西。同一张卡上三个呈现用 APP 图标、最小的那个用另一张图，用户读到的不是"两种渲染"，而是"两个图标"——宝宝在真机上就是这么读的。

**让 `selection` 继续按容量截断，`starting` 原样。** 落选：那样"顺序"与"名额"仍然缠在一个函数里，测试只能从截断后的结果反推顺序；分开之后 `selection` 是纯顺序、`starting` 是纯门控，两个都能单独断言。

## Consequences

- **锁屏卡现在是"一张卡 = 一列会话"。** 360pt 宽、3x 的仓外 harness（`ImageRenderer`，按实测高度）量到的高度：2 行 **114pt**、3 行 **152pt**、1 行（rows 缺省合成） **76pt**、旧卡 **82pt**、等回答（2 行＋问题块贴在等待那行里） **150pt**。五张图的绝对路径见交付回报。
- **问题块贴到了它所属的行里，卡也矮了 2pt**：块从"列表末尾的一块"移进等待行之后，等回答那张卡 152 → **150pt**，而块与它上面的状态只隔行内 2pt、与下一行隔 6pt——近邻关系由间距说，不靠再画一条线或一个点。
- **行的两种顺序各钉了一条断言**：`theSynthesizedRowFollowsTheSelection`（更新的 running + 更旧的 waiting → `selection`/`starting` 给 waiting，合成行就是 waiting）与 `wireRowsKeepTheBridgeOrder`（wire 顺序正着、反着都原样画，问题块跟着走第一/第二条 waiting 行），另有 `oneQuestionIsWrittenOnTheFirstWaitingRowOnly` 钉住"一个问题只写一次"。
- **计数行的中点保留**：`2 running · 1 waiting` 与主屏卡 `WidgetCopy.counts` 是同一种写法（同一件事用同一种写法），不算标点干结构的活；选项之间仍然只用 `optionSpacing` 的间距、不加中点。
- **行读成了一列，头部没有压过行内容**：五张 PNG 里行名左缘同线、行内状态紧贴其下，行间 6pt 明显大于行内 2pt；头部计数行与行名同为 13pt，但它是 secondary、只有等待时加重，行名是 primary semibold。
- **四词表的防御在像素上也验过**：出图用的 wire 夹具**故意**带中文状态（`正在执行` / `有待回答的问题`），还有一张合成行夹具的 `statusLine` 也是中文——五张 PNG 里没有任何一句中文状态，行上印的是 `Running` / `Waiting for your answer`。名字侧同样是 wire 夹具带路径组、图上只剩会话名。
- **行里的状态词从 4 个起、到 4 个止**：一张 fresh 卡上每一行的 `status` 一定属于 `SessionActivityState.phraseTable`（可测不变式）；具体动作（"Running tests"）不再上卡。这是 §30 与桥侧对齐的直接代价，收益是锁屏上不会出现宿主或桥的自由文本。
- **仍有一处没有收窄**：灵动岛的展开态/紧凑态仍直接读 `content-state.statusLine`（它按 §29.7 本来就该是那四个词，但客户端没有像行那样做词表校验；reducer 自己产出的 `Stopped: <reason>` / `Session closed` 也不在四词表里）。要不要在 `claimLine` 上也校验，需要另定——那会改变岛现在能说的一句话。
- **旧卡只剩名字。** `cardRows(isStale:)` 把状态清空，`SessionActivityLockFacts` 同时撤掉计时与计数行——一张旧卡不许再声称任何事，这一条与 §29.7 的 "As of …" 是同一条纪律。
- **一个会话一张卡的时代结束**：`cardCapacity = 1`。想在锁屏上看见更多会话，靠的是桥往 `rows` 里多送几行（最多 3），不是靠多开卡。
- **删掉两个符号**：`SessionActivityState.moreRunningLine`（"N more running" 由头部计数行取代，已无读者）与 `SessionActivityAttributes.displayTitle`（卡面不再画 `workspace · name`，VoiceOver 逐行读行名，也已无读者——与上一轮删 `title` 同一条理由：没有读者的版本不留）。
- `SessionActivityLockMetrics` 少了两档（`kicker`、`name`/`claim` 的 15）多了 `count` / `rowName` / `rowStatus` / `rowSpacing`；这一面现在只用 {11, 13}，预算仍是 {11, 13, 15}。
- [island-card-faces](2026-10-22-island-card-faces-and-display-name.md) 里关于**锁屏卡**的那几段（15pt 头条、11pt kicker、四段版式）由本条收窄：那些字现在只活在行里，头条那一档不再出现在这张卡上；那条记录关于灵动岛与显示名的部分仍然成立。`SessionActivityDisplayName` 本身一个字没改，行名与合成行的名字都走它。
- [three-live-cards](2026-10-21-three-live-cards-and-the-running-list.md) 的"最多三张""选择即截断""右槽两个以上画计数"三条被本条取代；它关于 `runningCount` 语义、`sessionId` 登记、`relevance-score`、容量不驱逐的推理仍然成立，本条沿用。
- **桥侧不在本仓**：`rows` 真的被送出来、以及桥怎么在 3 行里挑会话，都是另一个变更。本仓能证明的是协议文本、解码宽容、渲染规则与容量规则（`swift test` 892 例）以及锁屏卡的离屏像素。
- **灵动岛 minimal 现在是 APP 图标（14pt = 42 设备像素），不是剪影。** 锁屏卡与行的排版本轮没有把岛拉进 PNG harness：岛的两个呈现仍然只有名字 + 一句 claim（不画行），minimal 仍然只画一个图标框，换的只是框里那张图。
- **未证明**：① 真机 platter 上这些高度会不会被裁（本轮没拍真机锁屏，只有仓外 `ImageRenderer`）；② 系统给的高度比内容高时卡根那层 `maxHeight: .infinity` 的中点居中（内容高度下它是空操作）；③ 浅色/深色锁屏下次要色与 primary 的对比度；④ 402pt 以外更窄屏幕的表现（本机只有 402pt 真机）；⑤ 等回答时"问题块在行下面"这个排法只有离屏图，没有人眼在真机上的判断；⑥ 灵动岛的行没有动，也没有重新测（它仍然只有名字 + 一句 claim，不画行）；⑦ **14pt 的 APP 图标在真机上到底糊成什么样没有在本轮拍**——这条改动是照宝宝真机观察的要求做的，"42 像素够不够"要下一次真机锁屏/岛截图才说得准。
- 兼容的代价写在明处：老桥（minor ≤ 17）送来的卡永远只有合成那一行，"一张卡排多行"要等桥侧那个变更落地才在真机上看得见；在那之前客户端不会因此降级或隐藏卡片。
