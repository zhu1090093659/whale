# Agent Note: 品牌蓝收敛到 #9AC0E9，其余颜色整体改成浅色系

Status: implemented

## Problem

用户看过上一版浅蓝/白实物后给了新方向：**整个 APP 的蓝统一到品牌蓝**，除白色以外的其他颜色一并重新调成浅色系，整款产品围绕一个品牌蓝和纯白构成。取值表归 [上一轮重录](2026-10-18-whale-light-blue-reskin.md) 所有，所以这条记录说明取值被取代，不重写那条记录的决策。

品牌取值在同一个下午迭代了两次：先按用户给的 `#6FA5E0` 落地并装到真机，用户看完真机实物说"这个蓝色太深了，换为 `#9AC0E9` 试试"，于是锚点改为 `#9AC0E9`。两次的实测差异记在下面第 1 节末尾，因为"浅到什么程度还算品牌色"是这条记录要回答的核心问题。

另一个必须先说清的事实：品牌蓝压在白底上 `#6FA5E0` 是 **2.58:1**、`#9AC0E9` 是 **1.89:1**，都不到字形要的 3:1，更不到文字要的 4.5:1；白字压在它们身上同样是这个数。也就是说"所有蓝都是品牌蓝"与"文字可读"不能同时成立。这一点在动笔前问过用户，方向是品牌锚方案（第 1 条）；本记录照此实现。

## Decision

### 1. 品牌锚：品牌蓝只做填充，文字与字形用它同色相的加深版

角色名一个没动，落点仍然只有 [Remote/App/DesignSystem.swift](../../../../ios/App/DesignSystem.swift) 的 `DSColor`（23 个 hex），**视图代码没有改色**。

- `accentFill = #9AC0E9`：全站唯一以满强度出现的品牌蓝——主按钮、选中的筛选丸、on 状态的胶囊底。它上面永远压深墨 `onAccent #08283C`（**8.04:1**），不压白字（白字在这里只有 1.89:1）。
- `accent = #3272AE`：同一色相往下压到能画字的一档，且是这一档里**最浅**的合法值——再浅一档（`#3374B0`）在 `accentField` 上就掉到 4.39:1。实测 **5.06:1** on 白、**4.64:1** on `surface2`、**4.51:1** on `accentField`。tab bar tint、图标字形、"你"的作者标签、链接动作全走它。
- `accentText = #2A68A3`：再深一档，只给夹在正文里的内联链接用（**5.82:1 / 5.34:1**）。
- `accentSoft = #9AC0E9 @ 12%`：选中行与玻璃 tint 的底色，仍然是品牌蓝本身的一层薄雾。

同一轮里锚点从 `#6FA5E0` 换成 `#9AC0E9`，只有两处数值跟着动，这正是"锚点只做填充"这个结构的作用：

| | #6FA5E0（首版） | #9AC0E9（现行） |
|---|---|---|
| 品牌填充 on 白 | 2.58:1 | **1.89:1** |
| 深墨字 on 品牌填充 | 5.90:1 | **8.04:1** |
| 可读蓝 `accent` | #2F6FAC，5.26:1 | #3272AE，**5.06:1** |

### 2. 浅色系：白面 + 品牌色相的极浅色，墨色整档提亮

- 面：`canvas` / `surface1` 保持**纯白 #FFFFFF**；`surface2` #EFF6FD、`separator` #DCE7F2、`glassStroke` #CFDDEC 全部是品牌色相的极浅色，浅色外观里**没有一块中性灰**。
- 墨：正文 `onSurface` 由 #10243A（15.72:1）提到 **#2B4258（10.38:1）**，明显更轻，仍是深墨而不是浅墨——再浅就会跌破 AA。
- 次级/三级文字：因为墨色本身变浅，旧的 75% / 65% 会掉到 4.2:1 / 3.8:1，所以透明度提到 **80% / 74%**（5.77:1 与 4.88:1）。层级仍由字号与字重承担，透明度只做强化。
- `supporting`：#4C6480 → **#54708F**，在 `surface2` 上仍有 4.71:1。
- 语义色保留色相，整体提亮但仍过 AA：`ok` #2E8F66、`okText` #1C7653、`warning` #9A6511、`danger` #BC463A、`neutral` #8291A6、`neutralText` #5E7188；横幅底 `dangerField` #FDF0EE、`accentField` #EAF3FC、`warningField` #FCF5E6。危险仍是砖红而不是品牌蓝——"失败"不该读成品牌色。

### 3. 深色模式保留，同族重算

深色不是把浅色调暗，仍是一张独立取值表：画布 `#0A1826`、白面 `#112235`、`#17304A`、分隔 `#27435C`。这里品牌蓝**自己就能过 7.12:1**（`surface2` 上），所以深色下 `accent` 与 `accentFill` 是同一个值；`accentText` 抬到 `#B4D5F2`（10.54:1），`onAccent` 仍是深墨 `#06243A`（8.39:1）。

### 4. 头部两个圆形控件右对齐到同一条轨道

同一轮里用户还指出页面右上"这两个按钮要右对齐"：状态圆（导航栏里的 link mark，系统玻璃圆，53.3pt）与筛选胶囊（列表 chrome 行里的 44pt 圆）右缘不齐。真机实测（3x，屏宽 1206px）：

- 状态圆的右缘 x=1159，距屏右 **15.7pt**（等于内容轨道 16pt）。
- 筛选胶囊的右缘 x=1109，距屏右 **32.0pt** —— 比状态圆多缩进了一个 `contentInset`。

原因在 [Remote/App/SessionListView.swift](../../../../ios/App/SessionListView.swift)：chrome 行（以及搜索行）显式写了 `trailing: DS.Metric.contentInset`，而 `List` 本身已经贡献了一次 16pt 的内容缩进，于是控制层落在 32pt 上，比导航栏自己的控件内缩一格。修法是这两行的 trailing 改成 **0**，让控制层的右缘回到 16pt 轨道；leading 保持 16pt 不动（那是卡片内容自己的左缘，与卡片正文对齐，不是缺陷）。搜索行同改，因为它在同一个槽位里替换这一行。

改完在真机上复测：筛选胶囊右缘 x=1157（距屏右 **16.0pt**），状态圆右缘 x=1159（**15.3pt**），两者相差 2px（0.7pt），是抗锯齿边缘而不是布局差——改前这一对是 32.0pt 与 15.7pt。两者直径不同（53.3pt 与 43.7pt），所以右缘对齐后圆心仍相差约 4.8pt，这是对的：对齐的是边缘，不是圆心。

### 5. 被否掉的

- **字面执行"所有蓝都等于品牌蓝"**：会把文字和状态点压到 1.89:1，等于公开撕掉 `DesignSystem.swift` 头部的 AA 契约。
- **把 `accent` 也拉到品牌蓝那一档**：同上，链接、tab 选中文字、"你"的作者标签全部降到 1.89:1。`accent` 只能停在 5.06:1 这一档，这是"品牌色很浅"的必然代价。
- **只做浅色、删掉深色模式**：暗环境白屏糊脸。
- **只调背景与填充、正文和语义色不动**：观感几乎不变，等于没执行"其他颜色也换浅色系"。

### 6. 没动的

`Remote/App/Automation.swift:423` 的 `UIColor.systemBlue` 是 DEBUG fixture 生成一张 64×64 JPEG 的**图片内容**，不是界面颜色，保留。

### 7. 实测表（sRGB 相对亮度公式，脚本按位计算，不是目测）

角色名 → 组合 → 实测 → 门槛。浅色与深色各一张，全部达标。

#### Light

| role | pair | measured | need |
|---|---|---|---|
| body | onSurface on canvas (#2B4258 / #FFFFFF) | **10.38:1** | 4.5 |
| body | onSurface on surface2 (#2B4258 / #EFF6FD) | **9.53:1** | 4.5 |
| secondary | secondaryLabel 80% over surface1 (#556879 / #FFFFFF) | **5.77:1** | 4.5 |
| secondary | secondaryLabel 80% over surface2 (#526679 / #EFF6FD) | **5.45:1** | 4.5 |
| tertiary | tertiaryLabel 74% over surface1 (#627383 / #FFFFFF) | **4.88:1** | 4.5 |
| tertiary | tertiaryLabel 74% over surface2 (#5E7183 / #EFF6FD) | **4.63:1** | 4.5 |
| supporting | supporting on surface2 (#54708F / #EFF6FD) | **4.71:1** | 4.5 |
| accent | accent on surface1 (#3272AE / #FFFFFF) | **5.06:1** | 4.5 |
| accent | accent on surface2 (#3272AE / #EFF6FD) | **4.64:1** | 4.5 |
| accent | accent on accentField (#3272AE / #EAF3FC) | **4.51:1** | 4.5 |
| accentText | accentText on surface1 (#2A68A3 / #FFFFFF) | **5.82:1** | 4.5 |
| accentText | accentText on surface2 (#2A68A3 / #EFF6FD) | **5.34:1** | 4.5 |
| onAccent | onAccent on accentFill (#08283C / #9AC0E9) | **8.04:1** | 4.5 |
| ok | ok 状态点 on canvas (#2E8F66 / #FFFFFF) | **4.01:1** | 3 |
| okText | okText on canvas (#1C7653 / #FFFFFF) | **5.58:1** | 4.5 |
| okText | okText on ok@14% 徽章底 (#1C7653 / #E2EFEA) | **4.72:1** | 4.5 |
| warning | warning on canvas (#9A6511 / #FFFFFF) | **4.95:1** | 4.5 |
| warning | warning on warningField (#9A6511 / #FCF5E6) | **4.56:1** | 4.5 |
| danger | danger on canvas (#BC463A / #FFFFFF) | **5.15:1** | 4.5 |
| danger | danger on dangerField (#BC463A / #FDF0EE) | **4.63:1** | 4.5 |
| neutral | neutral 状态点 on canvas (#8291A6 / #FFFFFF) | **3.21:1** | 3 |
| neutralText | neutralText on canvas (#5E7188 / #FFFFFF) | **5.01:1** | 4.5 |
| field | onSurface on accentField (#2B4258 / #EAF3FC) | **9.26:1** | 4.5 |
| field | onSurface on dangerField (#2B4258 / #FDF0EE) | **9.33:1** | 4.5 |
| field | onSurface on warningField (#2B4258 / #FCF5E6) | **9.56:1** | 4.5 |
| hairline | separator on surface1 (#DCE7F2 / #FFFFFF) | **1.25:1** | 装饰线 |
| hairline | glassStroke on canvas (#CFDDEC / #FFFFFF) | **1.38:1** | 装饰线 |

#### Dark

| role | pair | measured | need |
|---|---|---|---|
| body | onSurface on canvas (#E8F1FA / #0A1826) | **15.70:1** | 4.5 |
| body | onSurface on surface2 (#E8F1FA / #17304A) | **11.81:1** | 4.5 |
| secondary | secondaryLabel 78% over surface1 (#B9C3CF / #112235) | **9.03:1** | 4.5 |
| secondary | secondaryLabel 78% over surface2 (#BAC7D3 / #17304A) | **7.83:1** | 4.5 |
| tertiary | tertiaryLabel 70% over surface1 (#A7B3BF / #112235) | **7.55:1** | 4.5 |
| tertiary | tertiaryLabel 70% over surface2 (#A9B7C5 / #17304A) | **6.59:1** | 4.5 |
| supporting | supporting on surface2 (#9DB4CC / #17304A) | **6.31:1** | 4.5 |
| accent | accent on surface1 (#9AC0E9 / #112235) | **8.50:1** | 4.5 |
| accent | accent on surface2 (#9AC0E9 / #17304A) | **7.12:1** | 4.5 |
| accent | accent on accentField (#9AC0E9 / #10283C) | **7.97:1** | 4.5 |
| accentText | accentText on surface1 (#B4D5F2 / #112235) | **10.54:1** | 4.5 |
| accentText | accentText on surface2 (#B4D5F2 / #17304A) | **8.82:1** | 4.5 |
| onAccent | onAccent on accentFill (#06243A / #9AC0E9) | **8.39:1** | 4.5 |
| ok | ok 状态点 on canvas (#4BC48C / #0A1826) | **8.17:1** | 3 |
| okText | okText on canvas (#55D096 / #0A1826) | **9.26:1** | 4.5 |
| okText | okText on ok@14% 徽章底 (#55D096 / #193941) | **6.37:1** | 4.5 |
| warning | warning on canvas (#E9B85C / #0A1826) | **9.80:1** | 4.5 |
| warning | warning on warningField (#E9B85C / #33270E) | **7.98:1** | 4.5 |
| danger | danger on canvas (#FF9083 / #0A1826) | **8.17:1** | 4.5 |
| danger | danger on dangerField (#FF9083 / #3A1D1B) | **6.98:1** | 4.5 |
| neutral | neutral 状态点 on canvas (#93A3B7 / #0A1826) | **6.97:1** | 3 |
| neutralText | neutralText on canvas (#B4C4D6 / #0A1826) | **10.08:1** | 4.5 |
| field | onSurface on accentField (#E8F1FA / #10283C) | **13.23:1** | 4.5 |
| field | onSurface on dangerField (#E8F1FA / #3A1D1B) | **13.41:1** | 4.5 |
| field | onSurface on warningField (#E8F1FA / #33270E) | **12.80:1** | 4.5 |
| hairline | separator on surface1 (#27435C / #112235) | **1.57:1** | 装饰线 |
| hairline | glassStroke on canvas (#2E4C68 / #0A1826) | **2.01:1** | 装饰线 |

### 8. 渲染证据

iPhone 17 真机（1206×2622 @3x），`-WhaleRosterFixture 1` 夹具启动；深色与浅色各一张：

- 浅色：Sessions（`docs/evidence/2026-10-18/ui-2026-10-18-brand-roster-light.png`）、Tasks（`docs/evidence/2026-10-18/ui-2026-10-18-brand-board-light.png`）
- 深色：Sessions（`docs/evidence/2026-10-18/ui-2026-10-18-brand-roster-dark.png`）、Tasks（`docs/evidence/2026-10-18/ui-2026-10-18-brand-board-dark.png`）

四张都是 `Wordbook Demo` 模拟器（iOS 27.0，1206×2622 @3x）按 fixtures 启动的渲染，不含任何真实会话。逐像素精确匹配计数（整图，不是抽样）：

- 浅色 Sessions：`canvas #FFFFFF` 2 485 234 px、`accentField #EAF3FC` 130 343 px（提示条）、`dangerField #FDF0EE` 211 545 px（失败条）、`onSurface #2B4258` 34 052 px、`accent #3272AE` 1 904 px（搜索/筛选字形与 tab tint）、`accentText #2A68A3` 597 px（"Pair"）。
- 浅色 Tasks：`accentFill #9AC0E9` **15 472 px**（选中的 "All 6" 丸底）、`onAccent #08283C` 346 px（丸内文字）、`surface2 #EFF6FD` 55 146 px（标签丸）、`separator #DCE7F2` 48 472 px（卡片描边）。
- 深色 Sessions：`canvas #0A1826` 1 155 428 px、`surface1 #112235` 1 360 205 px、`accent #9AC0E9` 1 904 px（tab 选中图标）、`accentText #B4D5F2` 597 px。
- 深色 Tasks：`accentFill #9AC0E9` 19 509 px、`surface2 #17304A` 55 118 px、`separator #27435C` 48 514 px。

真机（iPhone 17）另跑过一轮同样的 fixture 构建，用于第 4 节的对齐实测：品牌填充 `#9AC0E9` 在真机截图上 11 321 px。真机截图是 Display P3 编码，直接读字节是 `#9AC0EA` 一类的值，转成 sRGB 后才等于设计值——这一点值得记住，否则会误判"手机上的颜色不对"。

三处平台行为的边界，如实记录：

- **tab bar 选中项不是 tint 原值**：玻璃 vibrancy 之后整体暗一档（上一轮 tint `#0B6A99` 时实测原值，本轮 tint `#3272AE` 实测偏暗数级），改不动，也不必改——仍在同一色相上。
- **列表行分隔由系统绘制**：`listRowSeparatorTint(DSColor.separator)` 只是给系统一个 tint，实测合成值约 `#EDF0F3`，不是 `#DCE7F2` 原值。卡片描边才是原值。
- **`glassStroke` 只在自绘玻璃面板上出现**：系统 tab bar 不消费它。

## Alternatives considered

- **字面执行"所有蓝 = 品牌蓝"**：文字、字形、状态点全部 1.89:1（`#9AC0E9`）/ 2.58:1（`#6FA5E0`）。视觉上最"统一"，代价是放弃 `DesignSystem.swift` 头部写死的 AA 契约。问过用户，未选。
- **让 `accent` 跟着品牌蓝一起变浅**：链接与 tab 选中文字会降到 1.89:1。未选，理由同上。
- **只做浅色、删掉深色模式**：代码更简单，暗环境白屏。问过用户，未选。
- **只调背景/填充/分隔，正文与语义色维持旧强度**：改动最小，观感几乎不变。
- **正文墨色再浅一档**（如 #44688A，5.84:1）：对白底只剩 5 字头余量，玻璃 chrome 与 `surface2` 上会掉到边缘；取 #2B4258。
- **不动透明度、只换墨色**（`secondaryLabel` 仍 75%、`tertiaryLabel` 仍 65%）：实测掉到 4.2:1 / 3.8:1，破 AA；提高到 80% / 74%。
- **把状态圆从导航栏挪进 chrome 行**：能天然对齐，但会推翻 §H"状态标记待在导航栏、不占页面高度"的决定，且两个控件的直径与语义都不同。改为只修 chrome 行的 trailing 缩进。

## Consequences

- 浅色外观里不再有中性灰：任何一块非白面都带品牌色相，需要新的中性面时得先想清楚是不是品牌色相的浅色。
- 品牌蓝越浅，"填充"和"字"之间的色差越大：主按钮会明显比旁边的图标浅。这不是失误，是 AA 的代价；要更统一就得放弃文字可读性。
- `accent` 已经贴着 AA 下限（`accentField` 上 4.51:1）：以后任何背景变更都要重跑那张表，不能再"顺手调深一点"而不量。
- 深色模式下 `accent` 与 `accentFill` 是同一个 hex，改一个必须同时改另一个。
- chrome 行的 trailing 缩进是 0 而不是 `contentInset`，它依赖"List 自己贡献一次 16pt"这个前提；换列表样式时必须重新量右缘，否则两个圆会再次错开 16pt。
- 23 个 hex 是唯一落点：任何一处裸色值都会绕过这张表与它的实测。

## 取代关系

本记录取代 [2026-10-18 浅蓝/白重录](2026-10-18-whale-light-blue-reskin.md) **第 1 节的配色取值表**；那一条的其余决策（tab bar 用系统原生玻璃、两个根页面同一个标题左缘、图标的处理方式）不受影响。[ui-liquid-glass.md](../../../../docs/ui-liquid-glass.md) §2 U3 的取代指针同时指向本记录。
