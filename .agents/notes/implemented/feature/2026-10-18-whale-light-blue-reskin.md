# Agent Note: Whale 换肤为浅蓝/白，并把 U3 的配色锚点换成自己的调色板

Status: implemented

## Problem

[ui-liquid-glass.md](../../../../docs/ui-liquid-glass.md) §2 的 U3 把配色锚死在仓内 DeepSeek 蓝白（`#4d6bfe` / `#7c91ff`）。用户看过实物后否掉了这个方向：产品主题应当是**浅蓝 + 白**、整体浅色系，蓝要读成一个产品色而不是系统链接蓝；深色模式保留，但要在同一蓝色家族里重做，不能是中性色反转。同一轮里还有两件事：tab bar 要有 iOS 26 那种选中项落在玻璃"镜片"下的观感；App 从来没有图标，springboard 上是空白占位。

U3 是冻结文档里的决策，不能就地改写，所以取代关系记在这里，docs 里只留一行指针。

## Decision

### 1. 配色：U3 被本记录取代

> 本节的取值表已被 [2026-10-18 品牌蓝重录](2026-10-18-brand-blue-reskin.md) 取代（品牌锚改为 `#6FA5E0`、其余颜色整体浅色化）；本节其余判断（角色名冻结、语义色不并入品牌 ramp、发丝线口径）不变。

角色名一个没动（`accent / accentSoft / accentFill / onAccent / supporting / canvas / surface1 / surface2 / separator / onSurface / secondaryLabel / tertiaryLabel / ok / okText / warning / danger / neutral / neutralText / dangerField / accentField / warningField / glassStroke`），只换值，因此所有视图零改动编译通过。落点在 [Remote/App/DesignSystem.swift](../../../../ios/App/DesignSystem.swift) 的 `DSColor`。

- **浅色**：白面（`#FFFFFF`）压在带一点自身色相的画布（`#EFF6FD`）上；一条浅蓝 ramp —— `accent #0B6A99`（文字/字形强度）、`accentFill #8FCDEF`（浅蓝填充）、`onAccent #08283C`（深墨字）。
- **`onAccent` 不再是白色**：这是本轮唯一有争议的取值。浅色系要求填充是浅蓝，而白字压在 `#8FCDEF` 上只有约 1.9:1，任何 AA 都过不了。把"填充上画什么"改成深墨后，同一对颜色在浅色是 8.81:1、深色 7.47:1，填充才可能保持浅。
- **深色不是中性反转**：画布 `#08111D`、白面 `#101C2B`、`#17263A`、分隔 `#24374E` 都带同一蓝相；`accent` 抬到 `#74C6EE`（对深画布 9.98:1），`accentFill` `#5DB7E2`。深色不是把浅色调暗，它有自己的取值表。
- **语义色保持语义**：`ok` 绿、`warning` 琥珀、`danger` 砖红，以及三个 `*Field` 横幅底，都不并入蓝色 ramp。危险横幅在深色里仍是暖暗红（`#3A1E1C`），因为"失败"不该读成品牌色。
- **发丝线低于 3:1 是事实，不隐瞒**：`separator` 1.27:1（浅）/1.42:1（深）、`glassStroke` 同量级。3:1 的发丝线画出来是一张"带边框的卡片"，不是一条分隔。文件头已把这条从"发丝线过 3:1"改成实测口径。

对比度用 sRGB 相对亮度公式实测（脚本按 12 个字节位计算，非目测），浅色与深色各一张表：

### Light

| role | pair | measured | need |
|---|---|---|---|
| body | onSurface on canvas (#10243A / #EFF6FD) | **14.43:1** | 4.5 |
| body | onSurface on surface1 (#10243A / #FFFFFF) | **15.72:1** | 4.5 |
| secondary | secondaryLabel 75% over surface1 (#4C5B6B / #FFFFFF) | **6.96:1** | 4.5 |
| secondary | secondaryLabel 75% over canvas (#48586B / #EFF6FD) | **6.68:1** | 4.5 |
| tertiary | tertiaryLabel 65% over surface1 (#64717F / #FFFFFF) | **4.99:1** | 4.5 |
| supporting | supporting on canvas (#4C6480 / #EFF6FD) | **5.60:1** | 4.5 |
| accent | accent glyph/text on canvas (#0B6A99 / #EFF6FD) | **5.45:1** | 4.5 |
| accent | accent on surface1 (#0B6A99 / #FFFFFF) | **5.94:1** | 4.5 |
| onAccent | onAccent on accentFill (#08283C / #8FCDEF) | **8.81:1** | 4.5 |
| ok | ok graphic on canvas (#12855A / #EFF6FD) | **4.26:1** | 3.0 |
| okText | okText on canvas (#0B6E49 / #EFF6FD) | **5.77:1** | 4.5 |
| okText | okText on badge fill (ok 14%) (#0B6E49 / #DEEEE8) | **5.24:1** | 4.5 |
| warning | warning on canvas (#8A5B08 / #EFF6FD) | **5.38:1** | 4.5 |
| danger | danger on canvas (#C0291E / #EFF6FD) | **5.39:1** | 4.5 |
| neutral | neutral graphic on canvas (#788798 / #EFF6FD) | **3.37:1** | 3.0 |
| neutralText | neutralText on canvas (#55637A / #EFF6FD) | **5.58:1** | 4.5 |
| field | onSurface on dangerField (#10243A / #FDECEA) | **13.75:1** | 4.5 |
| field | danger on dangerField (#C0291E / #FDECEA) | **5.13:1** | 4.5 |
| field | onSurface on accentField (#10243A / #E6F3FC) | **13.92:1** | 4.5 |
| field | accent on accentField (#0B6A99 / #E6F3FC) | **5.26:1** | 4.5 |
| field | onSurface on warningField (#10243A / #FBF2DF) | **14.13:1** | 4.5 |
| field | warning on warningField (#8A5B08 / #FBF2DF) | **5.27:1** | 4.5 |
| hairline | separator on surface1 (#D8E6F2 / #FFFFFF) | **1.27:1** | 3.0 |

### Dark

| role | pair | measured | need |
|---|---|---|---|
| body | onSurface on canvas (#E9F2FB / #08111D) | **16.75:1** | 4.5 |
| body | onSurface on surface1 (#E9F2FB / #101C2B) | **15.17:1** | 4.5 |
| secondary | secondaryLabel 75% over surface1 (#B3BCC7 / #101C2B) | **8.94:1** | 4.5 |
| secondary | secondaryLabel 75% over canvas (#B1BAC4 / #08111D) | **9.65:1** | 4.5 |
| tertiary | tertiaryLabel 65% over surface1 (#9DA7B2 / #101C2B) | **7.04:1** | 4.5 |
| supporting | supporting on canvas (#9AB0CA / #08111D) | **8.52:1** | 4.5 |
| accent | accent glyph/text on canvas (#74C6EE / #08111D) | **9.98:1** | 4.5 |
| accent | accent on surface1 (#74C6EE / #101C2B) | **9.04:1** | 4.5 |
| onAccent | onAccent on accentFill (#03202E / #5DB7E2) | **7.47:1** | 4.5 |
| ok | ok graphic on canvas (#45D08D / #08111D) | **9.62:1** | 3.0 |
| okText | okText on canvas (#45D08D / #08111D) | **9.62:1** | 4.5 |
| okText | okText on badge fill (ok 14%) (#45D08D / #173539) | **6.64:1** | 4.5 |
| warning | warning on canvas (#EFBB55 / #08111D) | **10.75:1** | 4.5 |
| danger | danger on canvas (#FF8B7C / #08111D) | **8.33:1** | 4.5 |
| neutral | neutral graphic on canvas (#8B99AB / #08111D) | **6.53:1** | 3.0 |
| neutralText | neutralText on canvas (#AEBBCC / #08111D) | **9.73:1** | 4.5 |
| field | onSurface on dangerField (#E9F2FB / #3A1E1C) | **13.43:1** | 4.5 |
| field | danger on dangerField (#FF8B7C / #3A1E1C) | **6.68:1** | 4.5 |
| field | onSurface on accentField (#E9F2FB / #0E2637) | **13.74:1** | 4.5 |
| field | accent on accentField (#74C6EE / #0E2637) | **8.18:1** | 4.5 |
| field | onSurface on warningField (#E9F2FB / #33280F) | **12.79:1** | 4.5 |
| field | warning on warningField (#EFBB55 / #33280F) | **8.21:1** | 4.5 |
| hairline | separator on surface1 (#24374E / #101C2B) | **1.42:1** | 3.0 |

### 2. tab bar：用系统原生玻璃，不自绘

先查了本机装的 SDK（Xcode 27.0 / iPhoneSimulator27.0，部署目标 iOS 26）再决定：

- `TabView` + `.tabItem` 在 iPhone 上**已经**渲染成 iOS 26 的浮起玻璃 tab bar：选中项落在一枚玻璃选中丸里，item 的图标与文字取 tint 色。这份观感就是用户指的那根参考本身，系统给的，不是仿的。
- 之前选中项显示为系统链接蓝，因为 `RootView` 从没设过 tint。加 `.tint(DSColor.accent)` 一行后，实测选中项文字最深像素 `(6,100,146)`，即 `#0B6A99` 的抗锯齿值。
- SDK 里**没有**任何 API 能改这枚选中指示器：`UITabBar` 只有 2010 年代的 `selectionIndicatorImage`（一张位图铺在选中项背后，会把玻璃换成栅格，是降级），SwiftUI 侧没有任何 selection-lens 入口；全 SDK 也搜不到 backdrop 放大原语（`magnif*` 只命中手势）。
- **保真度边界（说清楚）**：原生选中丸把身下的内容"磨砂吃掉"而不是"放大"。实测：选中的 tasks 丸压在白卡上时，丸内底色从 `255` 降到 `235`（约 8% 压暗），卡片边缘与文字在丸内只剩糊影，量不到任何几何放大；同一条卡片边线在丸外 `2539` 行、丸内不可见。所以"镜片会放大身下内容"这一条，原生不提供，本机 SDK 也提供不了 —— 自绘同样提供不了（SwiftUI 没有采样并放大背景的图元，唯一路子是把滚动内容层复制一份再缩放，那既违反 U2，也越过了"不得重构页面"的边界）。
- 未选中态在滚动内容之上仍清楚：实测未选中文字对 bar 自身底面 18.22:1（浅）/15.52:1（深），band 内最差 12.93:1。
- 玻璃仍只在控制层：内容行与 transcript 一律实底，U2 未改。

渲染证据：Sessions 选中（`docs/evidence/2026-10-18/ui-2026-10-18-roster-light.png`）、Tasks 选中（`docs/evidence/2026-10-18/ui-2026-10-18-board-light.png`）、深色同两张 -dark（`docs/evidence/2026-10-18/ui-2026-10-18-roster-dark.png`） / -dark（`docs/evidence/2026-10-18/ui-2026-10-18-board-dark.png`），以及放大的四张 `docs/evidence/2026-10-18/ui-2026-10-18-tabbar-sessions-light.png``docs/evidence/2026-10-18/ui-2026-10-18-tabbar-tasks-light.png``docs/evidence/2026-10-18/ui-2026-10-18-tabbar-sessions-dark.png``docs/evidence/2026-10-18/ui-2026-10-18-tabbar-tasks-dark.png`。

### 3. 两个根页面的标题：同一个左缘

原实现把标题放进 `.principal`，导航栏按"尾簇占剩多少"居中它，于是 Sessions 落在 x=160、Tasks 落在 x=16 —— 同一份代码，两个左缘。改成：

- [Remote/App/DesignSystem.swift](../../../../ios/App/DesignSystem.swift) 的 `dsRootBar` 把标题放进 `.topBarLeading`，并挂 `.sharedBackgroundVisibility(.hidden)`：不加这一条，iOS 26 会把前导槽位的条项包进一枚玻璃胶囊，标题就变成 27pt 的丸而不是一个标题。
- 标题本体抽成 `DSRootTitle`，两个根页面共用一个视图：一种字号、一种字重、一个左缘，还带 `.fixedSize(horizontal:)`（工具条只按尾簇剩下的宽度提议，不固定就截成 "Ta…"）。
- 空 `.navigationTitle("")`：名字由 `DSRootTitle` 画，平台再画一遍就是两个页首。被 push 的会话详情不受影响，它有自己的标题与返回键。
- 实测（1206×2622，@3x）：Sessions 标题墨迹 minX=**17.0pt**、Tasks 标题墨迹 minX=**17.0pt**（= 内容轨道 16pt 加 1pt 字形侧承），两者 midY 都是 83.5pt，尾簇墨迹 midY 84.0pt。

### 4. 图标：接线完成，画的是一稿

`Remote/App/Assets.xcassets/AppIcon.appiconset` 一张 1024pt 的白色底、浅蓝鲸鱼（`#3D9FD6` 身体 + `#8FCDEF` 喷水 + `#0A2540` 眼睛），已在 [Remote/project.yml](../../../../ios/project.yml) 挂 `ASSETCATALOG_COMPILER_APPICON_NAME: AppIcon`，`xcodegen generate` 重新生成工程。springboard 已能看到图标（渲染（`docs/evidence/2026-10-18/ui-2026-10-18-springboard-icon.png`））。**没有做设计迭代**：这是一稿，风格偏"简笔"，够 60pt 可辨但不是终稿。

补记（同日晚，用户要求用生图模型出图标）：这一稿已由 magpie 的 image MCP（`magpie mcp image` 的
`generate_image`，模型 `codex/gpt-image-2.5`）生成的图取代。生成两次后取第二稿：浅蓝 `#7DC4F2` 满幅底 +
白色鲸鱼，尾鳍与身体连成一体、眼睛是小编号圆点、三滴水花。生图的构图偏下、且背景有极淡的渐变，因此**用脚本
做了一次归一化**（把背景压成单一底色、取非背景包围盒、按 68% 画宽缩放后居中），再覆盖
`AppIcon-1024.png`：不留接缝，缩到 60pt 仍可辨（主屏渲染（`docs/evidence/2026-10-18/2026-10-18-ui-springboard-icon-magpie.png`）、
1024 原图（`docs/evidence/2026-10-18/2026-10-18-ui-appicon-1024.png`））。提示词与驱动脚本不在版本库内
（`Remote/build/gen_app_icon.py`，build/ 被忽略）；要复现只需照着这段描述重写一次提示词。

再补记（同日，用户给出角色参考图后改稿）：用户要的是参考那头"鲸鱼女仆"角色做图标。用同一个
`generate_image`，把参考图作为 `reference_images` 传进去（这就是 MCP 支持"参考图生成"的用法），提示词改成
图标构图：头肩半身、占画面约 70%、正面微笑、平涂 3–4 色、浅蓝 `#8FCDEF` 满幅底、无文字、缩到 60pt 仍可辨。
产出即当前图标（1024（`docs/evidence/2026-10-18/2026-10-18-ui-appicon-mascot-1024.png`）、
主屏（`docs/evidence/2026-10-18/2026-10-18-ui-springboard-icon-mascot.png`））。它自带均匀底色，无需像上一稿那样
归一化；下半身出血裁切是有意的半身像构图，不是裁错。前一版纯鲸鱼图标仍留在
`docs/evidence/2026-10-18/2026-10-18-ui-appicon-1024.png`，要回退就是把它覆盖回 `AppIcon-1024.png`。

再补记（同日，用户否掉"蓝当主色"）：用户看真机后指出"颜色变成青蓝色、不好看"，并且明确**白色应当是最大面积，
蓝色只做点缀**。这里原先有两个错：(a) `accent #0B6A99` 色相 199°，已经落在青绿一侧，所以读起来是青色；
(b) `canvas #EFF6FD` 让淡蓝铺满整页，蓝色事实上成了主色。改法（值不动角色名）：

| 角色 | 旧（light） | 新（light） |
|---|---|---|
| `canvas` | #EFF6FD | **#FFFFFF** |
| `surface2` | #E4EFF9 | #F4F6F9 |
| `separator` | #D8E6F2 | #E3E7EC |
| `glassStroke` | #D3E2F0 | #DDE3EA |
| `accent` | #0B6A99 | **#3894E2**（色相 207°，白底 3.23:1，够图形） |
| `accentText` | —（新增） | **#1F6FB2**（白底 5.28:1，够正文） |

两处配套：`dsCanvas()` 顶部那层 accent wash 由 0.45/240pt 降到 **0.12/160pt**——它现在只用来让白卡片的圆角
不溶进白页，不是一块色带；"Pair""Change"两个把 accent 当文字用的位置改走 `accentText`，否则 13pt 文字只有
3.2:1。渲染：白底名册（`docs/evidence/2026-10-18/2026-10-18-ui-white-roster.png`）、
看板（`docs/evidence/2026-10-18/2026-10-18-ui-white-board.png`）、
深色（`docs/evidence/2026-10-18/2026-10-18-ui-white-roster-dark.png`）。深色表未改，仍是蓝黑底 + 提亮 accent。
一条取证教训：`19 sessions` 曾在截图里"消失"，那是 `.contentTransition(.numericText())` 的中途帧——同样的
状态多等 5 秒就正常，所以**取图要等计数动画停下来**，不要把动画中间帧当缺陷。

再补记（同日，用户指出标题与计数行之间留空过大）：两个来源叠加。`.listStyle(.insetGrouped)` 会在第一个
section 上方保留自己的顶部内边距，而这一屏的第一行本来就是 chrome 行、自带节奏，两者叠出一条 ~100pt 的死带；
同时 `dsCanvas()` 那层 accent wash 到 160pt 就结束，正好切在头部行的中间，露出可见的接缝。改法：
`SessionListView` 加 `.contentMargins(.top, 0, for: .scrollContent)` 去掉平台内边距；`dsCanvas()` 顶部 wash
**整个去掉**（页面已是纯白，wash 只剩制造接缝的作用，卡片靠 hairline 分隔就够）。渲染：
紧凑头部（`docs/evidence/2026-10-18/2026-10-18-ui-roster-tight-header.png`）。

## Alternatives considered

- **自绘 tab bar**（`GlassEffectContainer` + `glassEffectID`/`@Namespace` + `.interactive()` 玻璃，复用 `.dsGlass`）：这是被明确允许的 B 路线，落选原因是它换不到参考里那一点。自绘能拿到 `.interactive()` 的按压形变与 `glassEffectID` 的合并动画，但拿不到放大（见上），同时会丢掉系统 bar 的角标渲染、按 item 的无障碍语义、滚动边缘效果与 minimized 行为，还要自己补安全区与遮挡逻辑。宁可保住原生，把"不放大"作为事实写清。
- **`UITabBar.selectionIndicatorImage`**：能换选中指示器的位图，等于把玻璃换成一张栅格图，深色/浅色、滚动背景、动态字号各要一张，全部退化。落选。
- **`accentFill` 保持饱和深蓝 + `onAccent` 白色**：AA 最容易过，但那样主按钮是一块深蓝，跟"浅色系、浅蓝 + 白"直接冲突，且浅蓝 ramp 只剩 accent 一个角色承载品牌。落选。
- **深色沿用中性反转（`#171719` 一族）**：用户明确要在同一蓝家族里重做深色。落选。
- **标题继续 `.principal` 居中，把差异写进文档**：上一轮就是这么做的，被用户按着两张截图否掉。落选。
- **藏掉两个根页面的导航栏，在内容里自绘 header 行**：机制 2，能省掉工具条的槽位规则，但要改两个屏幕的滚动结构与安全区，且会把返回/push 的语义拆成两套。机制 1 已经拿到同一左缘，故不采用。

## Consequences

- 冻结的 [ui-liquid-glass.md](../../../../docs/ui-liquid-glass.md) 只加了一行指针指向本记录；U1/U2/U4 与 §5 的签名契约仍然有效，**U3 的配色锚点作废**，配色事实看这里与 `DSColor`。
- `onAccent` 由白改深墨是有扩散面的取值：任何"深色底 + 白字"的新组件都要按 `accentFill/onAccent` 这一对来量，不能默认白字。
- 深色的 `accent`（`#74C6EE`）比浅色的 `#0B6A99` 亮得多，这是刻意的：同一个语义、两种亮度，不是同一个值两边用。
- 发丝线仍低于 3:1，文件头已改成实测口径；若以后有人要求发丝线过 3:1，要动的是 `separator`/`glassStroke` 的值与整屏观感，不是这条记录。
- 未验证、不声称：真机上的玻璃折射与触感、VoiceOver 全流程、滚动静止帧率、图标的设计评审结论。会话详情页在 push 后不显示 tab bar（系统默认），因此 tab bar 的取舍只覆盖两个根页面。
