# Agent Note: 分栏详情列把会话页右簇挂回标题行尾

Status: implemented

## Problem

2026-10-31 用户看 Duo 展开态（iPhone Duo 模拟器内屏，2853×2007 px = 951×669 pt，详情列 638 pt）报了
一件事：会话页那组胶囊——左边读出口菜单「…」，右边链接记号——跑到了窗口右缘那条竖栏里，落在返回键
下面，而标题行（工作区那行 + 会话名）右侧空着。窄屏上它就在标题行右侧；同一台设备的宽屏上它离标题
两行远。

搬走它的不是这一页的布局，是平台。分栏的详情列是一个挂在 `NavigationSplitView` detail 一侧的
`NavigationStack`，而那一列的 bar 不给 trailing 项留槽：页面自己的 `.topBarTrailing` 项被搬进窗口
右缘的竖栏——返回键与 tab 胶囊所在的那一条。同一份 `BarCluster` 在 sidebar 那一列就还在 bar 里
（名册的 `[+ ●]`），两列两种落点，说明位子由列决定，不由控件决定。

## Decision

- [SessionDetailView](../../../../ios/App/SessionDetailView.swift) 多一个构造参数 `inSplitDetail`
  （默认 false）。只有 [RootView](../../../../ios/App/RootView.swift) 的 `sessionsColumns` detail
  一侧传 true；同一页 fork 出来的子代理页跟着传下去，它是同一列里的同一页。
- 为 true 时 `.principal` 那一项自己收下右簇：`HStack { titleBlock; readoutsCluster }`，右簇落在
  标题行的尾部；`.topBarTrailing` 那一项不再声明。为 false（紧凑档）时一个字节没变：标题一项、右簇
  一项，右簇仍在 bar 的右槽里。
- 右簇抽成 `readoutsCluster(run:)`，两个挂点用同一个视图：点击、无障碍标识（`session-readouts`、
  `link-mark`）与颜色不可能分叉。`run` 由调用点传进来，不在这里再把名册遍历一遍。
- 标题块抽成 `titleBlock(runningWord:)`，原来那一串修饰符（理想宽度哨兵、无障碍合并、spoken label）
  原样跟着它走，紧凑档那一项的内容与修饰符逐条相同。
- 这枚胶囊的成员与节奏不变，归
  [2026-10-28-session-bar-cluster-and-connecting-mark.md](2026-10-28-session-bar-cluster-and-connecting-mark.md)
  与 [2026-10-28-bar-cluster-one-rhythm.md](2026-10-28-bar-cluster-one-rhythm.md)；本轮只改它的挂点。
- 位子走构造参数而不走环境：在 detail 那一列挂 `.environment(\.splitDetail, true)` 实测到不了页面
  （同一次运行的日志：`NAV splitDetail false page regular`），而页面读到的 `widthClass` 是 regular
  ——那是 tab 层那一次量测的结论，分不清列那一次有没有生效。bar 的内容本身也由平台托管，位子必须是
  页面自己拿在手里的值，与 `BarCluster` 那两个属性同一条理由。

## Alternatives considered

- **按宽度档位判（`widthClass != .compact` 时挂标题行尾）。** 落选：宽度回答的是"这一屏能摆多宽的
  内容"，不回答"这一页挂在哪一列"。分栏的详情列窄到 compact 时（Duo 任意姿态都到不了，iPad 上会），
  胶囊会照旧跑回竖栏，同一个缺陷换一档宽度复现。
- **把右簇留在 `.topBarTrailing` 里等它跟着标题行。** 做不到：搬走这一项的是平台；
  `.sharedBackgroundVisibility` 只改这一项的玻璃底，不改它的宿主。
- **在 `.principal` 里给右簇自己画一枚玻璃药丸，让分栏与紧凑档长得一样。** 落选：药丸是 bar 给
  trailing 项的共享背景，再画一层就是第二套玻璃；`DSGlassRole.control` 的注释写着它的前提是"没有
  别的玻璃面把它包住"，而条本身就是玻璃面。
- **把标题搬进内容区，连胶囊一起画在内容行的头。** 落选：两行标题现在是 `.principal`，
  `.toolbarBackground(.visible)` 让转录从它底下穿过，
  SessionHeaderUITests (`Remote/UITests/SessionHeaderUITests.swift`, retired) 也按它的位置断言；
  搬走等于改窄屏像素与那条门禁，而缺陷只在宽屏一支。
- **会话页不再分栏。** 落选：分栏是这一屏存在的理由，胶囊的位子不是。

## Consequences

- Duo 展开态（`Atlas · Onboarding copy review`，同一会话、同一落点）：读出口字形从竖栏里的
  (879.3, 203.3)–(894.7, 218.7) pt 搬到标题行尾的 (811.7, 40.7)–(826.3, 55.3) pt，链接记号的绿点
  紧随其右 (842.0, 42.7)–(852.7, 53.3) pt；竖栏里只剩返回键与 tab 胶囊。截图：
  改前（`docs/evidence/2026-10-31-duo-split-cluster-before.png`）、
  改后（`docs/evidence/2026-10-31-duo-split-cluster-after.png`）。两张的转录落点相差几个
  像素（尾钉是竞态，见 `SessionDetailView` 里 tail pin 那条注释），可比的区域是同一块 bar 带。
- **唯一可见差异：那枚药丸没了。** 紧凑档的胶囊带玻璃底，因为它是 bar 的 trailing 项、玻璃是平台给
  这一项的共享背景；进了 `.principal` 就没有。两个字形因此直接落在条的面材上，槽宽与间距不变
  （`DS.Metric.barGlyphSlot` = 32）。要恢复药丸只能自己再画一层玻璃，理由见上面的备选。
- 窄屏回归：iPhone 17（402 pt），同一会话同一位置，改前改后 bar 带 0 个像素差、正文 0 个像素差，
  只有状态栏时钟与一处圆角 ≤1/255 的抗锯齿不同。做法是同一个干净 HEAD worktree 编两次：先 HEAD，
  再把本变更的 patch 打上去。截图：
  改前（`docs/evidence/2026-10-31-narrow-cluster-before.png`）、
  改后（`docs/evidence/2026-10-31-narrow-cluster-after.png`）。
- 未证明：Duo 外屏（466×678 pt）的改前/改后。内屏展开时外屏那一路截出来是全黑
  （`xcrun simctl io … screenshot --display=<外屏>` 出纯黑图），而姿态切换只走 Device Hub 的 GUI，
  本轮被明令不许动。窄屏结论因此落在 iPhone 17 那条 lane 上。
- 未证明：分栏下的一次真实点击。点击、无障碍标识与颜色共用同一份 `readoutsCluster`，这是结构证据，
  不是触摸证据。
- 登记待查（本轮未改）：在分栏 detail 那一列注入的自定义环境键到不了页面。若 `widthClass` 也走不通，
  那一列的"按列宽排版"就一直只是 tab 层那一次量测的结论——即
  [2026-10-22-foldable-width-adaptation.md](../feature/2026-10-22-foldable-width-adaptation.md) 里 M4
  说的"量测点下移到列"在运行时并未生效。本轮只证到自定义键这一件事，`widthClass` 分不清（两处量到
  的都是 regular），所以按假设记在这里，不当结论用。
- 返回键现在在竖栏里只有它自己：它是平台给详情列这个栈的返回控件，右簇搬走后上下的邻居是状态栏与
  tab 胶囊。没有为它补控件——那会是另一件事。
