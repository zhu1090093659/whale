# Agent Note: 宿主注入上下文的展示密度收成三档，默认仍是折叠

Status: implemented

## Problem

[2026-10-20-context-blocks-as-folded-rows.md](2026-10-20-context-blocks-as-folded-rows.md) 把每一块注入上下文折成了一行，五万字符的提醒不再把对话挤出屏幕。但那一轮的结论是「折叠」而不是「密度」：折叠解决的是一次读数，没有回答「读完之后还想让它占多少地方」。三种需要被同一个折痕压在同一档上：

- 有人读 runtime snapshot 是为了核对宿主当时相信什么，他要能点开全文；
- 有人只想知道这条会话里宿主插了几句什么话，他要一行摘要且不需要点开；
- 有人读的是自己写的对话，任何插入的块都是噪音。

## Decision

新增 [HostContextDisplay](../../../../ios/Sources/RemoteKit/HostContextDisplay.swift)：`public enum HostContextDisplay: String, CaseIterable, Sendable`，三档 `folded` / `summaryOnly` / `hidden`。

1. **三档而不是一个开关**。「更少」有两种形状，代价不同：一行仍在页面上（`summaryOnly`），和一行也不画（`hidden`）。一个开关必须把其中一种当成「关」，另一种就没有位置。
2. **渲染谓词归模型，不归视图**：`drawsSurface`（画不画卡片表面）、`allowsBody`（正文能不能展开）、`showsChevron`（行尾有没有折叠箭头），外加 `secondaryLine(for:)`（行下那一句是块的字节数还是块自己的首行）。下一轮的渲染接线只读这些结论，不再自己 switch。
3. **`secondaryLine(for:)` 是唯一把三档拉开的函数**：`folded` 仍回答 `InjectedContext.summary`（字符数与行数，就是今天画的那一句）；`summaryOnly` 回答 `previewLine`——块自己的首行、空白压成一个空格、单行；`hidden` 回答 nil。仅摘要档点不开，所以摘要必须是内容：字节数挂在一条打不开的行下面，只能说「宿主讲了很多话」。
4. **默认值是 `folded`，并且默认档不许改变现有观感**。这是这次变更的硬约束：设置项只对愿意打开它的人有效，谁都没动过设置时，页面必须和加这个设置之前一模一样。测试把它钉成断言（默认档的 `secondaryLine` 等于 `summary`，三个谓词与今天的行为一致），而不是写在注释里。
5. **存储用单个 `@AppStorage("WhaleContextBlocks")` 存 rawValue**，取值经 `HostContextDisplay(stored:)`：缺键与非法拼写都回答 `folded`。
6. **设置页落在「会话页」组内**（[SettingsView.swift:575](../../../../ios/App/SettingsView.swift)），控件沿用这一组已有的分段 `Picker`，标识符 `settings-context-blocks`（[SettingsView.swift:583](../../../../ios/App/SettingsView.swift)），切档即时写盘；行下那句解释读的是当前档自己的 `sentence`，因为三档的差别正是「读者将不再看到什么」，一个词说不完。

7. **渲染接线只读谓词，不认档位名**：`ContextBlockRow`（[SessionDetailView.swift:4082](../../../../ios/App/SessionDetailView.swift)）从同一个键读 `@AppStorage("WhaleContextBlocks")`（[SessionDetailView.swift:4093](../../../../ios/App/SessionDetailView.swift)），经 `HostContextDisplay(stored:)` 解析后只问四件事：`drawsSurface` 决定这块表面画不画，`allowsBody` 决定走折叠行还是静态行，`showsChevron` 决定行尾那枚箭头（[SessionDetailView.swift:4239](../../../../ios/App/SessionDetailView.swift)），`secondaryLine(for:)` 决定行下那一句。折叠档仍是原来那段 `VStack`——Button、展开后的正文、同一处 `dsContentSurface`、同一份 padding——一字未改，所以默认档的像素与加这个设置之前相同。
8. **`summaryOnly` 是没有折叠器的同一行**：整行不是 Button（[SessionDetailView.swift:4159](../../../../ios/App/SessionDetailView.swift)）。禁用态控件也算控件——它占触摸目标、自称 dimmed、并且承诺一个这一档没有的动作。正文分支在这一档根本不存在，所以「正文永不绘制」是结构性的，不是运行时条件。
9. **`hidden` 的形态是整行不画**，`if display.drawsSurface` 的 else 分支为空。三条理由：①`drawsSurface` 的语义就是「有没有这块表面」，画一条更窄的痕迹等于把「已隐藏」实现成「更小」，而选这一档的人要的是页面里没有它；②任何痕迹要么可点——那就留下了一块不可见的点击区——要么不可点——那就是一个没有名字、没有动作的可访问性元素，或者一个只对眼睛有意义的记号，两条都被这一轮的验收禁掉；③`VStack` 里 `EmptyView` 不产生子视图，所以整行消失不留间距鬼影。「留一条 0 高度痕迹」在几何上与它等价，在可访问性树上却完全不同，所以取前者。
10. **三档的 a11y 形态各自成立**：折叠档是一个控件（label 读 `readableLabel`，value 是 `expanded`/`collapsed`，hint 是 `Host context. Expands it in full.`/`Collapses it.`）；仅摘要档是一个静态文本元素（`children: .ignore` + label + value=块自己的首行 + `isStaticText` 特征，**没有 hint**——hint 说的是「某个动作会发生什么」，这一档没有动作，而新造一句 hint 文案会落进那张正被另一条会话改着的词条表）；隐藏档没有元素。标识符 `context-block-<rawValue>` 不随档位变化，只在前两档存在：`hidden` 那一档正是用同一个标识符来证明缺席。
11. **仅摘要档的两行取吃缩放的档位**（`DS.Typography.l2`/`l4`，即 `.footnote`/`.caption2`），折叠档仍用固定 13/11（`chip`/`meta`）。两对在标准字号下逐点相同（footnote = 13、caption2 = 11），所以这一档是「折叠档减去箭头」；AX 字号下固定档停在 13/11，而自带内容就是第二行的这一档不能相对变小。
12. **切档把 `isExpanded` 归零**：`.onChange(of: display)`（[SessionDetailView.swift:4114](../../../../ios/App/SessionDetailView.swift)）挂在分支外层，所以穿过 `hidden` 那条「什么都不画」的路径也走到它。没有它，`folded 展开 → 更少 → folded` 会把展开态原样带回来——「更少」回来时比之前更长。

## Alternatives considered

- **用 RemoteKit 的 JSON blob（`WaitingCardPreferences` 那条路）**。落选：那条路存在的理由是「一条记录里有多个字段，需要一次原子写入」；本轮只有一个枚举，一个键就够。为一个字段引入 blob，代价是编码器、解码器、一个 store 结构体，以及「读不出来时回落」的第二套实现——而 `@AppStorage` 加 `init(stored:)` 已经把这几件事做完，设置页其余单值开关（`WhaleManualRosterOrder`、`WhaleBoardShowsSubtasks`）也是这个形状。
- **按宿主（per-host）存**。落选，且与既有决定冲突：手机的偏好不挂在连接上。换 origin 会重建 `SessionStore`，挂在连接上的偏好等于「只活到下一次换连接」；[client-notification-control](2026-10-31-client-notification-control.md) 已经为静音键判过同一条，并否掉了「把 origin 加进键」。同一个人在这台手机上看两台 Mac，想要的密度是同一个。
- **做成两档开关（折叠 / 隐藏）**。落选：丢掉的正是「想看一行内容但不想点」这一档，而它是三种需要里唯一没有旁路的一档——要 `hidden` 的人用两档也能达成，要 `summaryOnly` 的人不能。
- **把密度旋钮塞进每一条折叠行本身**。落选：同一页会出现 N 个入口，且与「设置归设置页」的既有分布冲突。
- **让视图自己 `switch display` 决定画什么**。落选：谓词写在模型里才可测；写进视图就只能靠截图证明，而截图证明不了「默认档与改动前一致」。

## Consequences

- **接线之后换档改变像素，默认档不变**：三档共用同一张卡的留白与 `dsContentSurface`，所以换档只改「这一行说什么、能不能开、还在不在」，不改这张卡的几何。折叠档的视图树与加这个设置之前逐行相同，默认档的像素因此仍是改动前那张（Duo 上的 folded 截图与 `summaryOnly` 截图同页对比：前者名字 13、字节数 11、行尾有箭头，后者名字 13、首行 11、无箭头）。
- **两个 DEBUG 注入口是为这一轮取证加的，不是产品路径**（[Automation.swift:164](../../../../ios/App/Automation.swift)、[Automation.swift:689](../../../../ios/App/Automation.swift)）：一条真实会话里的注入块在首回合开头，而会话页开在尾巴上，隔着几百行，截图点不到它；并且真机的注入块内容随会话而变，三档的读数需要一条长度已知的块。`-WhaleContextRow` 走 `SessionStore.armThreadFixtureForAutomation` 这条既有 DEBUG 臂（`transcript` 在 RemoteKit 里是 `private(set)`，App target 拿不到写权限），跑的是同一个 `SnapshotRenderer`，所以屏幕上的行就是宿主基线会产生的行。
- **`-WhaleContextSweep` 换的是同一个存储键**，不是第二个设置：`SettingsView` 的那次写盘是 `contextBlocksRaw = $0.rawValue`（[SettingsView.swift:583](../../../../ios/App/SettingsView.swift)），sweep 写的是同一个键、同一份 `UserDefaults`，行通过同一次 `@AppStorage` 读取反应。它存在的理由是一条既有设计：会话页在 compact 宽度上自己把 tab bar 藏掉（[SessionDetailView.swift:1025](../../../../ios/App/SessionDetailView.swift)），所以在 402/466pt 这一档，设置页够不到它将要改变的那一页——要让「切档时归零」在**同一页活着**的情况下被证明，驱动只能直接移动那个值。
- **UI 用例落在 ToolRowUITests.swift:149 (`Remote/UITests/ToolRowUITests.swift`, retired)**（既有 suite，未新建文件）：一条用例读完三档——折叠档是控件且 value 为 `collapsed`、点开后 `expanded` 且正文出现；仅摘要档不是控件、value 是块的首行、正文永不出现、没有折叠箭头；隐藏档整行不在树里（同一个标识符计数 0）；回到折叠档时 value 是 `collapsed`（展开态没有跟着回来）。duo 上两轮全绿：默认字号 154s、AX-XXXL 165s。
- **缺键回落与非法值回落是同一段代码**（`init(stored:)`），所以一个旧版本写下的未知拼写不会把页面变成空白页。
- **中文词条在同一次变更里补齐**：`Host context`、`Folded`、`Summary` 与三句解释句进了 [Localizable.strings](../../../../ios/App/zh-Hans.lproj/Localizable.strings)（1098 → 1104 条，仍按字节序，仍只有顶部一段注释），`Hidden` 早已是同一行（`已隐藏`），没有为同一个词再造第二条。那张表是手写的权威：片段与合并脚本都躺在 `Remote/build/i18n/`，而 `build/` 不入库（见 [chinese-localization-by-runtime-key](2026-11-02-chinese-localization-by-runtime-key.md)），D3 之后的每一轮都是逐轮把行插进表里并续写表头，重放任何一次片段合并都会抹掉那些行——所以这一轮直接改表，碎片一个字未动。
- **分段控件放三个词**：`Summary` 是压缩后的词，完整说法在行下的解释句里；402pt 屏宽下三段的截断情况没有截图取证。
- **`summaryOnly` 下空正文不给行**：`secondaryLine` 回 nil，块名单独站着，不画一条空行。
- **大字号下这一档会截断**：仅摘要档的第二行 `lineLimit(2)`，AX-XXXL 上只读得到「This is an automatically gen…」。这是「一行摘要」的代价而不是渲染缺陷：不截断就不是摘要，而是把正文搬回页面。
- **CRLF 正文压不成一行**：`previewLine` 按 `"\n"` 这个 Character 切行，而 CRLF 在 Swift 里是一个字素簇，所以一段用 CRLF 结尾的正文不会在换行处被切开，整段被压成一条很长的「首行」。宿主写的是 LF，本轮不动 `InjectedContext`（它在可写边界之外），这条按限制记录下来。
- **设置页分段控件那一半没有绿用例**：两条尝试都停在「Session page 折叠组未展开 / 展开后仍找不到分段控件」，UI 轮次已用尽，用例因此没有入库；写盘那一行是既有的、本轮未改的代码。页面这一半（同一个键 → 三个档位 → 归零）有绿用例与截图。
- **402pt 未证明**：无线 iPhone 17 这一轮装不上——`xcrun devicectl device install app` 两个名字（`00008150-001C225C3EBB401C.coredevice.local` 与 UDID 本体）都返回 `CoreDeviceError 4016`（`The device is not able to fulfill the requested usage assertion requirements`），没有新构建上机，所以 402pt 与最大字号下的真机证据都不存在；模拟器读数不被当作 402pt。
