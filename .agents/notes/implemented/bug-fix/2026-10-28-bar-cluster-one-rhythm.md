# Agent Note: 导航条那一簇字形，一个槽宽、一个 item

Status: implemented

## Problem

2026-10-28 用户连着两条反馈，说的是同一件事的两半：「你这三个按钮间距太大了吧，进行右对齐并减少间距」，以及「会话列表、Tasks界面顶部右侧的这个间距也要一起调整啊，保持相同的间距」。量出来是两件事叠在一起：

- **槽太宽**：每枚记号坐在 44pt 的方槽里（`DSIconButton` 的 `tapTarget`、菜单的 44 frame、记号自己的 44 frame），17pt 字形周围因此有 27pt 空气。
- **两段节奏**：页面自己的控件在一个 `ToolbarItem` 里，链接记号却在 chrome 那个独立的 `ToolbarItem` 里，bar 还要在两者之间插一段自己的间距。真机量：会话页字形中心 242.0 / 293.0 / 356.3 → 间隔 **51.0 / 63.3pt**，胶囊 169.3pt；名册 `+` 与记号 **48.3pt**，胶囊 92.9pt。同一簇里两段节奏，就是"间距太大"看得见的原因。

## Decision

1. 新增 `DS.Metric.barGlyphSlot = 32`：导航条里字形控制的槽宽（高度仍是 `tapTarget`）。`DSIconButton` 加 `slot` 参数（默认 `tapTarget`，调用点取值不同，不是恒值旋钮）。
2. `BarCluster`：一页的 bar 右簇只有一枚 item —— 页面自己的控件，然后是链接记号，间距 0。三个页面（会话页、名册、任务板两分支）都改用它。2026-10-30 补齐第四屏：Team 收件箱原先是 `.primaryAction` 里一枚默认 44pt 槽的 `+`，另加 chrome 自己那一枚记号，正是这里量出的"两段节奏"；用户看图指出来，按同一条契约改齐。
3. 页面自己拥有 `Chrome` 并交给 `dshChrome(chrome:)`；交进来即表示"这一页自己画记号"，modifier 于是不再占用 bar 的 trailing 槽。方向只能是这样：modifier 把状态注入页面的 *content*，而页面 body 早在它之前求值，页面读不到自己 modifier 装的 `@Environment(Chrome.self)`（本地实测：那一版渲染出来记号直接不见了）。
4. `DSHChrome` 的四个 sheet 从 `$chrome` 改成 `Bindable(chrome)`：状态可能是页面交进来的实例，没有 `@State` 的投影可拿。

## Evidence

真机 iPhone 17（`00008150-001C225C3EBB401C`），3x 像素换算成 pt：

| 页面 | 改前 | 改后 |
|---|---|---|
| 会话页（三枚） | 胶囊 169.3pt，间隔 51.0 / 63.3pt | 胶囊 105.5pt，间隔 34.0 / 30.3pt |
| 名册（两枚） | 胶囊 92.9pt，间隔 48.3pt | 胶囊 68.6pt，间隔 28.3pt |
| 任务板（两枚） | 同上（同一段两 item 结构） | 胶囊 68.3pt，间隔 28.3pt |

三处的簇右缘都停在 384pt 同一条线上（右侧仍是锚）。任务板那一张取自 `RootBarUITests/testTheBoardPutsItsTitleAndItsControlsOnOneRow` 的截图附件。

2026-10-30 补测 Team 一屏，Duo 模拟器外屏（1398×2034，3x），同一份启动参数（`-WhaleTeamFixture 1`）下把两屏并排量：

| 页面 | 胶囊 | `+` 字形中心 | 记号中心 | 两枚中心距 |
|---|---|---|---|---|
| Team（改后） | 928…1147 = 73.0pt | (990.0, 144.0) | (1075.0, 144.0) | 28.3pt |
| Tasks（同一次启动） | 928…1147 = 73.0pt | (990.0, 144.0) | (1075.0, 144.0) | 28.3pt |

两行逐像素相同，midY 差 0px：Team 的右簇现在就是任务板那一簇。未连接 hub 的那一态也截了：`BarCluster` 的 controls 为空时只剩一枚圆形记号，没有空胶囊。

两条真机用例通过：`SessionHeaderUITests/testTheStatusSheetSitsOnOneTrackInItsPairedState`（12.489s，证明记号搬进页面后 chrome 的 sheet 通道仍在）、`RootBarUITests/testTheBoardPutsItsTitleAndItsControlsOnOneRow`（14.825s，证明任务板那一簇的标题与两枚控件同排）。

未证明：深色外观；Duo 折叠形态（本次只用了外屏）；Team 那枚 `+` 的点击没有在本轮点过（按钮本身没动，只换了承载它的 item 与槽宽）。守卫补在 `RootBarUITests/testTheTeamInboxPutsItsTitleAndItsControlsOnOneRow`（Duo 上单跑通过，19.192 秒：标题 midY 48、两枚控件各自 32×44pt 且 midY 48）；它要设备或模拟器，不在 `make check` 的离线门禁里，所以日常仍靠那条用例手动跑。

## Alternatives considered

- **只收窄槽、不合并 item**：簇里仍是 32 与（32+bar 间距）两段节奏，正是这次要修的观感。
- **负 padding 把记号拽近**：两个 44pt 命中区会重叠，点哪一枚取决于层级，是拿行为换外观。
- **把 `Chrome` 提到 shell 层注入**：能让页面的 `@Environment` 读到，但 `RootView` 的文件头写着 "Chrome belongs to the screens…… cannot be attached here"，为一个间距改动推翻那条结构决定不值得。
- **槽收到 28 或更窄**：更紧，但 17pt 字形两侧只剩 5.5pt，命中区连成一片后每枚的边界读不出来；32 是"看得出间隙、点不错"的折中。
