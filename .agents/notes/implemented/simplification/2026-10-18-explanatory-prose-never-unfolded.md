# Agent Note: 说明性长句不在屏幕上摊开：一句可见，其余折叠

Status: implemented

## Problem

有四处（会话详情两处、配对页四处、附件表一处）把一段解释直接印在页面或表的底部：没有折起，也没有第二种读法。其中最刺眼的一处是
会话详情的重同步横幅——它在每次重同步时占满一整条带，说的是"正在拉全量基线，断线期间的事件不会重放"，而"这条链接正在重同步"
本来就已经由导航栏那个状态点表达；同一个事实在屏幕上说了两遍，其中一遍还每次重连都不消失。第二处是"这段历史在这台手机上看不了"
的横幅，它跟空状态重复。

规则因此定死：**explanatory prose never sits unfolded in a screen; one sentence visible, the rest behind
a disclosure, and a state that a control already shows is not restated in the body.**（说明性文字不在屏幕里摊开：
屏幕上最多一句，其余收进折叠；控件已经表达的状态，正文不再复述。）

## Decision

- `SessionDetailView` 删掉 `realignNotice` 常量与 `.alignment` 横幅。重同步由导航栏 `StatusDotControl` 的
  进度标记负责；它说不出、而读者确实要知道的那一条（断线期间的事件不会重放）改成一行的
  `StatusSheet`（`RootView.swift`，`status-resync`），仍在一次点击之内。
- `SessionDetailView` 删掉 `historyExplanation` 的 `.notice` 横幅，改由对话自身的空状态承载
  （`History is not readable from here`）。这不是重复而是必需：空状态只在 `historyStatus == .ready` 时画，
  而 `historyExplanation` 只在快照失败时被设置，两者从不同时出现——只删横幅会留下一个空白页。
- 新增 `DSDisclosure`（`DesignSystem.swift`）：一句可见，其余收进与 `DSBanner` 同款的下折（同一个 chevron、
  同一句 "Details"、同一条 44pt 以上的命中区），默认折叠。折叠只有一个做法，不做第二套手势。
- 折叠的两个读法共用一个主语：展开态显示 "Hide"，而不是 "Hide details"——标题为 "Why this matters" 的折叠
  张嘴变成另一个名词，是同一句话里换了主语。折叠另有稳定的 `accessibilityIdentifier`
  （`disclosure-<title>`，标题不随状态变）与 `accessibilityValue`（`expanded` / `collapsed`），
  所以断言可以关于状态，而不只是关于屏幕上的字。
- `PairingView` 的四处段落（设备密钥、令牌、已配对/未连上、解除配对）各留一句，其余进 `DSDisclosure`。
- `AttachmentSourceSheet` 的格式说明拆成一句可见 + `Formats` 折叠，并且不再藏在一个 camera 判断的 else 分支里：
  设备有没有相机不改变宿主接收什么格式。
- `DSBanner` 的三种 kind 各有一个稳定的 `accessibilityIdentifier`（`banner-failure|notice|alignment`），
  一条 UI 测试据此断言会话页上不再有 `.alignment` 与 `.notice` 横幅。断言落在标识符而不是那句话上。
- `Kind.alignment` 保留，并在 case 上写明"当前没有任何调用者，保留是因为缺席断言要用这个名字"：
  没人产的 case 若不留一句解释，下一个读者只能猜它是漏删还是有意。

### 逐处：折叠还是删除

第二句只是"为什么不发生"的话，删掉比折叠更对；只有当第二句承载有人会来查的信息时才折叠。

| 位置 | 选择 | 理由 |
|---|---|---|
| `SessionDetailView.controlExplanation` 未连接 | 删除多余一半 | 这一行是给操作者的，不是给写它的人："rather than queued into the void" 对拿着控件的人没有信息；留 "Not connected (label), so sending and attachments are off." |
| `SessionDetailView.controlExplanation` 回合进行中 | 压成一句 | 两个事实服务于同一个决定；在"一眼读完"的输入条里再放一个折叠，等于让人点开才知道自己该等 |
| `TaskDetailView` 执行目标 footer（三句） | 折叠 | "只有宿主目录里的模型"与"高于会话默认的权限不提供"正是看这一栏时会问的两个为什么（我的模型去哪了、这里为什么没有选项），属于有人会来查的信息 |
| `TaskBoardView` 新建卡片说明（两句） | 压成一句 | 第二句「卡片存在之后才能设」是"届时再说"的同义反复；落点与其余设定一句话说得完 |
| `TaskDetailView` 提示与描述 footer（两句） | 压成一句 | 两句都在说这张卡怎么被写回去，第二句不是要去查的东西 |
| `TaskDetailView` 计划 footer（两句） | 折叠（`disclosure-schedule`） | "用哪个时钟"是这一栏最常被问的一句，预设不碰时区正是答案 |
| `TaskDetailView` 标签 footer（两句） | 折叠（`disclosure-labels`） | 候选从哪来是可见的一半；宿主在运行前塞 prompt prefix 是另一半，只在有人问"这行前缀哪来的"时才有用 |
| `TaskDetailView` 未固定模型（两句） | 压成一句 | "那会用什么"与"所以没有阶梯"是同一个决定，折叠会让人点一下才知道接下来发生什么 |

同一个屏上出现多个折叠时，标题不足以区分，所以 `DSDisclosure` 接受一个可选的
`identifier`（缺省仍是 `disclosure-<title>`）：证据里的那条测试按 `disclosure-execution-targets` 定位，
不会因为同一张表里多了两个 "Details" 而在查询时撞成歧义。

### 拼接的接缝

把一段话拆成"一句可见 + 其余折叠"时，最容易出错的地方是**接缝**，不是句子本身：配对页那句曾经是
`"Not connected yet (link: \(store.link.label)\(linkDetail))"`，而 `linkDetail` 自带 `" — link: "` 前缀、
`LinkState.label` 又是写给日志的（`idle`/`closed`/`failed: <relay 原话>`），于是屏幕上出现了两个 "link:" 和一句
中继的原话。规则：**可见的那一句只由这个屏自己组词，不从别处拼**（`notConnectedSentence` 逐 case 写信人话），
机器文本一律进折叠（`linkReport`）。下一次把段落拆成摘要句时，先读一遍拼接后的整句，再读一遍每一半。

### 一处名词

配对页按钮从 "Unpair this device" 改为 **"Unpair this phone"**：这个 App 把被配对的这一端叫 "this phone"
（状态表、Settings、提示都是），"device" 留给宿主侧的记录（`device id`、"the device's row"）。
`PairingView` 里 "after the host forgets this device" 指的是宿主的名单，因此不改。

## Alternatives considered

- **只把横幅改短，仍然常驻**：重同步仍然要占一条带，而且"状态由控件表达"这条规则会继续被违反。
- **删掉横幅后什么都不补**：断线期间的事件不重放是协议 v1 的真实限制（`docs/protocol-v1.md` 的 `session.snapshot`
  语义），读者在日志里翻不到就会以为丢的事件是 bug。所以它没有消失，只是搬进了状态表。
- **给每个页面各写一个折叠控件**：折叠的打开/收起动画、命中区、无障碍提示会在三四处各写一遍并很快长歪。
- **把 `historyExplanation` 从 `SessionStore` 删除**：那是 RemoteKit 的公开面，且"为什么读不了"的措辞（子代理会话
  属于父会话）由 `HistoryExplanation` 一处拥有；页面换了一个承载位置，不构成删除它的理由。
- **四条 footer 一律折叠**：对"为什么不发生"的解释，折叠只是把噪音挪到一次点击之后；删掉那半句，屏幕立刻说的是
  操作者能做的事。
- **把折叠展开态写成 "Hide details"**：标题若是 "Why this matters"，展开后换了名词；同一控件里两个主语。
- **删掉 `Kind.alignment`**：那会让缺席断言失去它的主语——测试会继续绿，但它守的是一个不存在的名字。

## Consequences

- 详情页在重同步时不再改变高度：转录不再被一条横幅向下推，滚动位置也就不会在每次重连时跳一下。
- 读到不了的历史不再和 `openSessionProvenance` 争同一个位置：空状态接住解释，`historyExplanation == nil` 的
  隐藏条件保留，页面不会两处都说同一件事。
- `-WhaleSheet` 多了一个 `pairing` 值，DEBUG 专用，给"折叠态必须被渲染回读"这件事一个入口；发布构建里不存在。
- 折叠的展开与再折叠由两条 UI 测试按住：`testThePairingFoldRevealsAndHidesWhatItHolds`（配对表）与
  `testTheTaskCardKeepsItsCatalogReasonBehindAFold`（卡片列表 footer 里的折叠，那条路径要先滑动才到）。
- 证据：`docs/evidence/2026-10-18/ui-2026-10-18-pairing-fold-expanded.png`（展开）、
  `ui-2026-10-18-task-card-footer-folded.png`（折叠）、以及上一轮的
  `ui-2026-10-18-session-detail-no-resync-banner.png`、`ui-2026-10-18-pairing-disclosures-folded.png`、
  `ui-2026-10-18-attach-sheet-prose-folded.png`。
- 读者要看到理由需要一次点击。这是有意的代价：屏幕先给事实，理由随取。
