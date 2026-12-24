# Agent Note: 有行就画行 —— 名册与看板的空状态判据

Status: implemented

## Problem

真机日志（iPhone 17，2026-10-22 21:57–21:59）把这件事拍得很清楚：`t=+1709.927s ACTION session.list (since) -> mode=reset rows=1053` 与 `+1709.974s CACHE roster cache saved: 1053 row(s), 292154 byte(s)` 之后，切后台、socket 断、`+1735.127s LINK state=Reconnecting… attempt 4`，同一份日志在 `+1735.958s` 还写着 `SNAP wrote the shared snapshot: 1053 session(s)` —— 内存里 1053 行、磁盘上 292 KB，而屏幕上是一张 "Not connected / Link is Reconnecting… attempt 4"。

判据在 `SessionListView` 里是 `link.isLive || rosterIsCached`，而 `SessionStore.adoptRoster` 在**每一次**成功的 `session.list` 之后都把 `rosterIsCached` 置 false（即使行一条没变）。于是「有没有内容可画」在同一次启动里退化成了「链路活不活」这一个判据；空状态的第一个分支又是 `!link.isLive` → "Not connected"，于是链路一断，名册被一句关于套接字的话顶掉。控制条行用的是同一个判据，跟着一起消失。

看板那一屏是**正对照**：`TaskBoardView` 只要有卡就画卡、不看链路。但它自己的空状态同样先问链路（`!canReachBoard` 在 `board.snapshot == nil` 之前），所以"有快照、当前筛选下 0 张卡、链路又断"时它也说 "Not connected"。

## Decision

判据换成「有没有行」，三处一起改，并把判断搬进可测的纯逻辑：

1. **列表主体**：删掉外层包裹，改成 `RosterRender.body(rowCount:sessionsEmpty:link:rosterAsked:)` —— 有行就是 `.rows`，只有一行没有时才谈链路，用来在四句话里挑一句（`notConnected` / `listing` / `noSessions` / `noMatches`）。
2. **控制条行**：`RosterRender.showsControls(rowCount:link:) = link.isLive || rowCount > 0`。保留 `isLive` 这一项有明确理由：冷启时链路已 live、第一份名册还没回来，此刻就画控制条；只留 `rowCount > 0` 会让它等答案到达才出现，晚一帧把下面每一行推一次（KFL L1）。
3. **空状态第一判据**：`.notConnected` 只在 `sessions.isEmpty && !link.isLive` 时可达。有行、只是被搜索或 scope 藏了，落到既有的 `No matching sessions`。看板同构：`BoardRules.emptyReason(...)` 里 `hasSnapshot` 压过链路，七种原因（`unavailable` / `notPaired` / `notConnected` / `reading` / `hiddenSubtasks` / `noCards` / `emptySlice`）各归各位。

`rosterIsCached` **不改名、不改语义**：它仍然只说一件事——这些行来自磁盘、不是本链接的活答案；它从此不再是任何渲染判据的输入（`RosterRender.body` 收不到它，这就是"解耦"的证明方式），只剩 `SettingsView` 的两处缓存行在读。

视图只读结论，文案、图标、无障碍标识逐字未动；没有新增横幅（顶部链接标记已经报链路），没有新增颜色或组件。

## Alternatives considered

- **把 `rosterIsCached` 改名成 `rowsAreCached` 之类，再让判据继续读它**。落选：名字不是缺陷，判据才是。改掉之后判据仍然是"缓存态 vs 活答案"，而缺陷恰恰是"一次活答案之后缓存态被清掉"——那样只会让同一个洞换个名字。
- **在视图里直接写 `!flat.isEmpty`**。落选：SwiftUI body 无法断言，六个组合（冷启/热启 × 四种链路 × 缓存命中/未命中）只能靠人眼；抽成纯类型之后它们是九条 `@Test`。
- **保留"缓存的行也算可画"这条凭据**（即只把 `adoptRoster` 那行改掉）。落选：那等于让磁盘上的副本继续当"有内容"的凭据，而权威只该是宿主这次的答案或上一次的答案 —— 与"不引入第二份状态"的既有决策冲突。
- **链路断了就把行置灰或不可点**。落选：列表只负责导航，详情页自己说链路；置灰会让一次 4 秒的重连窗口看起来又像"没东西"。

## Consequences

- 断链时名册仍在屏上，"Not connected" 只在真的没有内容时说。视觉结论见交付时的真机截图；本记录只写判据与单测。
- 空状态与行仍是同一个列表槽的两个 case，切换不移动邻居；控制条的出现只跟"有没有行 + 冷启那一帧的 live"走。
- 看板那边顺手修掉了同一类错：有快照、筛空、断链不再是 "Not connected"。
- `SessionStore`、`AppModel` 的注释里仍提到 `rosterIsCached`（描述缓存语义，仍然成立），本次未改：它们不在这次改动的因果里。
