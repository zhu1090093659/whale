# Agent Note: 详情页的读法、底部锚定与一条控件轨道；状态条收成一个点

Status: implemented

## Problem

第一轮视觉修正（cb068b7）之后仍剩六处：详情页标题以裸 uuid 开场；短对话顶部对齐、最后一行与输入框之间空出
约 700pt；顶状态条、失败横幅、输入框三个控件层各自用了 s/m/l 三种内缩，内容线不在一条 x 上；子代理线程的
标题比子卡片正文靠左几个点；悬浮 tab 胶囊压住首页最后一行；短指纹是否真为等宽无法从代码断言。第二轮又追加
三项：状态条为一句状态占掉一整条玻璃带，配对入口只是一个字形，连接与日志两个调试入口留在 chrome 里；并且
tab 胶囊浮在已推入的会话详情页上，抢走输入框唯一需要的底部空间。

## Decision

- **标题的主次**：`SessionDetailView.sessionTitle` 与 `SessionRow.primaryText` 同一顺序——名字、否则
  workspaceShort、否则 id 尾八位；完整 id 移到标题下方一行（等宽、middle 截断），无障碍标签始终含全 id。
- **对话属于底部**：`SessionDetailView` 给滚动内容一个 `minHeight = 视口 − 顶部条高度` 的地板，非空时
  底对齐、空时居中。地板是布局而不是滚动，因此追加行只会向上生长，不会产生滚动跳变。
- **一条控件轨道**：`dsControlTrack()`（= `DS.Metric.contentInset`）是所有控件层的外沿；控件层自己的
  第一个元素统一内缩 `DS.Space.m`，于是状态点、横幅图标、输入面板的内容与对话卡片正文落在同一条 28pt 线上。
- **一组一个对齐关系**：线程标题前加一个固定 12pt 的标记槽（状态标记在槽内替换，宽度不变），标题与子卡片
  正文共用一条左边线。
- **首页底部**：列表 `.contentMargins(.bottom, DS.Metric.tabBarClearance)` 预留悬浮胶囊的高度加间隙。
  推送页 `.toolbar(.hidden, for: .tabBar)`：tab 是根层级的入口，会话详情自己拥有整条底部，输入框因此下移到
  安全区边缘，不再留一个胶囊大小的空档。
- **状态条收成一个点**：`StatusHeader` 的整条玻璃面板删除（首页、任务板、详情页共三处），链接状态改为导航栏
  右上的 `StatusDotControl`；句子、device id、配对与"Connection & diagnostics"移进 `StatusSheet`
  （点击或长按打开）。无障碍标签就是那句话，平台没有 hover，这是唯一诚实的"悬停"。
- **配对入口两处**：未配对时首页顶部一条 `PairPromptRow`（配对后消失），以及输入框里那条"未配对"说明改成可点；
  常驻入口在 Connection 表里的 `pairingRow`。
- **调试入口收进 Connection 表**：`server.rack` 与日志不再挂在 chrome 上；日志行用 `#if DEBUG` 门禁，
  release 构建里根本没有这一行。

## Alternatives considered

- **状态点留在页面里**（"一条轨道上的圆形玻璃芯片"）：那正是被否掉的那条面板的缩影——一个新的、悬在内容之上的
  全宽玻璃行只为了画一个点，而且在滚动后仍要另一套"交接给导航栏"的机制。选了导航栏右上，因为它在滚动前后都在
  同一个位置，且不需要第二套状态。
- **把日志留在 chrome 里**：被否。日志是调试设施，不是状态；它现在在 Connection 表里一行，且只在 DEBUG 构建存在。
- **用 Menu 代替弹层**：Menu 只能列条目，装不下一句完整的话和会换行的 device id。
- **搜索框保持常驻**：被否（K）。首屏最贵的一条横带被一个多数时候空的输入框占据；改成按钮后这一行同时容纳计数、
  running 筛选、搜索与排序。

## Consequences

- 放弃：首页与详情页的状态面板（含滚动后交接给导航栏的那套 `dsStatusScrollTracking`）。代价是"滚动后
  才出现的紧凑控件"这个概念不存在了，因为点始终在导航栏；换来的是每屏省掉一条 44–60pt 的带。
- 修正（合入前，dispatcher 复核时发现）：`DSStatusDot` 的 showsLabel:false 分支原本对每个角色都画字形，于是
  `.ok` 在导航栏渲染成绿色的 `checkmark.circle.fill`——"链接活着"被画成"已完成"，语义是错的。现在只有
  `.warning` / `.danger` 保留字形（紧急度必须一眼可见），其余角色是 11pt 纯圆点；"不能只靠颜色"由紧凑态按钮的
  无障碍标签承担，它的 label 就是完整句子。证据：`docs/evidence/2026-10-18/2026-10-18-ui-status-dot.png`（点）与
  `docs/evidence/2026-10-18/2026-10-18-ui-roster-nav-mark.png`（改前的勾，同一屏）。
- 追加（同一次复核）：看板的 `List` 补上 `.contentMargins(.bottom, tabBarClearance, for: .scrollContent)`。
  这个内缩原先只加在名册上，Tasks 页最后一张卡仍然压在胶囊底下——同一个缺陷的另一半，在
  `docs/evidence/2026-10-18/2026-10-18-ui-board-subtasks-hidden.png` 里可见。
- 证据搬迁：本轮关键渲染从被忽略的 `Remote/build/screenshots/` 复制进 `docs/evidence/2026-10-18-ui-*.png`
  七张，免得"证据只在那台机器上存在"。
- 已修（同一轮复核的第二遍）：看板 scope 芯片条在窄屏把最后一个芯片裁成半个词。根因是子任务开关与芯片行
  抢同一行的宽度，所以把开关从 `chromeRow` 移进导航栏（`TaskBoardView` 的 `ToolbarItem`，眼睛/划掉的眼睛，
  `accessibilityValue` 仍是 Shown/Hidden），芯片行独占整行。窄屏渲染：
  `docs/evidence/2026-10-18/2026-10-18-ui-board-narrow-toggle-in-toolbar.png`（iPhone 16e，1170×2532）——All 6 / To do 2 /
  Running 1 / Done 1 / Failed 1 全部完整可读，子卡仍带 "↳ Subtask" 徽标。
- 双向证据（此前只有"隐藏"一张图）：`UITests/TaskBoardUITests.swift` 新增
  `testTheSubtasksSwitchHidesThenRestoresChildCards`，真实点击走 shown → hidden → shown，逐步断言子卡存在、
  消失、回来，开关的 `value` 依次是 Shown/Hidden/Shown，父卡在隐藏时出现 "1 subtask hidden" 且恢复后消失。
  实跑结果：`Test Case ... passed (17.676 seconds)`，`** TEST SUCCEEDED **`。
- 已知未修：名册导航栏与计数行之间仍有约 90pt 空档，是可以再收回一行的空间。
- 复核修正（dispatcher 第三遍）：三处"机读语言/错误语汇"。`LinkState.retrying` 的 label 原为
  `retrying#6 in 14.4s`，改成 `Reconnecting… attempt 6, retrying in 14s`（同一事实，人话）；状态浮层里已配对时的
  主按钮原为名词短语 "Pairing and unpairing"，改成动词 `Unpair this phone`；后台任务控件原用齿轮
  （`gearshape.2` 读作"设置"），改成 `terminal`。`SessionHeaderUITests` 5/5 复跑通过。
- 三个看板 UI 测试的失败已定性为**既有缺陷、非本轮回归**：在 1eb509f（本轮改动之前）的独立 worktree 上跑同样
  三条，得到逐字相同的失败（`board-filter-archived` 命中点在 402pt 屏上 x=405.3 / 缺 `board-launch` /
  等不到横幅文本）。证据来自那次 baseline 运行，而不是"看起来像 flake"。
- 接受：`DS.Metric.tabBarClearance = 62` 是从首页渲染量出来的数（胶囊 49pt + 间隙 13pt），平台改胶囊尺寸时
  要重新量。
- 首页末端的证据无法用启动参数取得：`.defaultScrollAnchor(.bottom)` 与 `.scrollPosition(id:)` 在
  `List` 上都不移动列表（两次实测都是原位），所以那次渲染用了一次临时 XCUITest 的真实 swipe，
  截完即删；产品代码里没有为此留假钩子。搜索模式与状态弹层的渲染则各有一个 DEBUG 启动参数
  （`-WhaleSearch`、`-WhaleStatus`），因为它们要的是点击。