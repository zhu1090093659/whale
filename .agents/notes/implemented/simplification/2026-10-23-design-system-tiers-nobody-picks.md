# Agent Note: 设计系统里没人选中的档位

Status: implemented

## Problem

[DesignSystem.swift](../../../../ios/App/DesignSystem.swift) 里有一批档位从来没有被选中或读过。它们分两类，因为处置的代价不同：一类契约没有点名，删了不会有人在外面等它；另一类的名字写在冻结契约 [ui-liquid-glass.md](../../../../docs/ui-liquid-glass.md) 里，留着它等于让契约继续描述一份代码里的空位。

**第一类：契约没有点名。**

- 两枚排版令牌 `DS.Typography.glyphMicro`（落地前 :141，9pt）与 `badgeCount`（:142，10pt）。`grep -rn -w 'glyphMicro\|badgeCount' Remote/` 只命中这两行声明。这不是"暂时没人用"：本设计系统的字形走 `DSGlyph(size: CGFloat)` 的点值，不吃 `Font` 档，`DSBadge` 自己画图标用点值、画计数用 `l3.monospacedDigit()`；契约 §5 的 `enum Type { l1, l1Title, l2, l3, l4 }` 里也没有这两档。同一批加上去的 `meta`（:143）与 `chip`（:144）仍有读者，所以只有这两档是空的。
- 转发函数 `DS.Metric.widthClass(_:)`（:181-183）。`grep -rn -F 'DS.Metric.widthClass' Remote/` 为 0：视图读的是环境值 `.widthClass`（18 处 `@Environment(\.widthClass)`），判档落在 `RemoteKit.AdaptiveLayout` 的 `WidthClass.classify`。同一组八个转发里另外七个都有调用点。

**第二类：契约点了名。**

- `DSGlassRole`（落地前 :524-535）五个 case，而 `.dsGlass(` 的调用点全仓只有一处：[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift):1423 的 `.composer`（另一处在 DesignSystem.swift:1360 的注释里）。于是 `chrome` / `approval` / `sheet` 在 `glass` / `isInteractive` / `defaultTint` / `wearsHairline` 四张 switch 表里的分支从未被求值。
- `DS.Motion.exit`（:155-157）：`grep -rn -F 'DS.Motion.exit' Remote/` 为 0。退出路径由 `dsBannerTransition` 的 `AnyTransition` 表达，不经 `DS.Motion`；契约 §4.3 的退出列写的是"反向回到同一上沿"，用的不是这条曲线。
- `DS.Radius.sheet`（:55）：`grep -rn -F 'DS.Radius.sheet' Remote/` 为 0。sheet 表面实际用 `DS.Radius.card` 与 `chip`。
- `DS.Space.contentInset`（:47）：`grep -rn -F 'DS.Space.contentInset' Remote/` 只命中两行注释（:45、[RootView.swift](../../../../ios/App/RootView.swift):547），零代码读者；被读的是 `DS.Metric.contentInset`（43 处引用，声明只有一处）。它是一次转写，不是第二个档位。
- `DSBanner.Kind.alignment`（:1097）：20 处 `DSBanner(kind:` 全部落在 `.failure` 与 `.notice` 上（16 处写 `.failure`、3 处写 `.notice`，另一处是 `paired ? .notice : .failure`），没有生产者构造 `.alignment`。它同时是 `DSColor.warningField`（:418）的唯一读者。

## Decision

全删。用户 2026-10-26 的授权原话是"全删，连契约一起改"：两类一起收口，不再逐条拍板。

- 第一类直接删：`DS.Typography.glyphMicro`、`DS.Typography.badgeCount`、`DS.Metric.widthClass(_:)`。:137-144 那段档位说明同时改写——去掉 9pt 与 10pt 两行的层级约定，并写明字形走 `DSGlyph(size:)` 的点值、不吃字号档，否则注释会指向已经不存在的档。
- `DS.Space.contentInset` 删除，`DS.Metric.contentInset` 原样保留。它原来的注释自陈 "One value, two spellings, so both documents are true"；契约那一行改成 `Metric` 的拼写之后这句话没有存在的理由，注释随常量一起删。`RootView.swift:547` 那行注释里的旧名字同步改成 `DS.Metric.contentInset`，那里一直读的就是 `Metric`。
- `DSGlassRole` 只留 `.control` 与 `.composer`。`.composer` 是全仓唯一的 `.dsGlass` 调用点（`SessionDetailView.swift:1423`，调用点本身一个字没动）；`.control` 有契约名分（§4.2 的"控制层玻璃表面"、§5 的签名），留着。三个 case 与它们在四张 switch 表里的分支一并删；四张表本身保留，它们仍要给剩下的两个 case 各答一次。
- `DS.Motion.exit`、`DS.Radius.sheet` 删除。
- `DSBanner.Kind` 只留 `.failure` 与 `.notice`：`role` / `field` / `identifier` 三张表各删一行，`icon` 计算属性里那支 `ProgressView` 分支随之消失（它只服务 `.alignment`）。`DSColor.warningField` 一起删——它唯一的读者就是 `.alignment` 的 `field` 分支。
- 验收全部用 grep，不靠构建：见 `## Consequences`。

### 冻结契约改了哪几行

契约是冻结的，这次按用户授权在原地改写，并在 §2 的 U3 注记后面加了一条取代注记指向本记录（[决策记录规则](../../README.md)第 20 行：不改写历史、要说明取代关系、两边互链）。

| 契约位置 | 改前（行号为改前） | 改后 |
|---|---|---|
| §4.1 第一句（:38） | `DS.Space.contentInset = 16` | `DS.Metric.contentInset = 16` |
| §5 `Radius`（:123） | `chip=10, card=14, panel=20, sheet=28` | `chip=10, card=14, panel=20` |
| §5 `Motion`（:126） | `enter, exit, stateChange` | `enter, stateChange` |
| §5 `DSBanner`（:141） | `enum Kind { failure, notice, alignment }` | `enum Kind { failure, notice }` |

契约里那些名字为什么必须跟着走：§5 那张代码块不是注释，是"可用的档位只有这些"的清单。代码删了档位而契约留着名字，下一个人按契约写 `.dsGlass(.chrome, …)` 会直接编译不过，然后他会以为是代码错了——契约的职责恰恰是让这种判断反过来。`DSGlassRole` 的 case 列表在契约里只以 §5 那一行签名（`dsGlass(_ role: DSGlassRole, …)`）的形式出现，签名一个字没动：删的是 case，不是接口，所以那一行不需要改，也无从改。

契约 §2 的 U1–U4 一个字没动，包括 U2 那张"玻璃只铺控制层"的表面清单（导航/工具栏、顶部状态条、输入条、审批卡、sheet 表面）。它是"玻璃可以铺在哪"的范围决策，不是档位表；而 `chrome` / `approval` / `sheet` 这三个 case 在删掉之前也从来没有一个 `.dsGlass` 调用点——这次删的是空占位，不是已经铺上去的面，U2 的现状与改前完全一致。

## Alternatives considered

- **五个 case 全留。** 每个 case 都是一次"这里可以放玻璃"的邀请。本仓已经为同一件事删过一次 case（`banner`，见 [liquid-glass-design-system](../feature/2026-10-16-liquid-glass-design-system.md):58）；留着三个从未被选中的，等于把"一次违规"变成"一次默认"。
- **连 `.control` 一起删。** 它在冻结契约里有用途（§4.2 的"控制层玻璃表面"）与签名（§5 的 `dsGlass(_ role: DSGlassRole, …)`）。它本来就是一个合法档位，问题从来不在它身上；删它要连契约的口径一起改，换不到任何东西。
- **连 `.composer` 一起删、把玻璃改回内联。** 那是删掉一个正在使用的表面，属于视觉变更，不是收口。
- **把两枚令牌改成 9/10 的字号档。** 这正是它们当初的来路（把裸字号收成具名档），但字形根本不吃 `Font` 档——把令牌留着、把用法发明出来，是给设计系统加一条不存在的需求。
- **只删第一类，第二类留着等逐条拍板。** 这是本记录落地前的状态，也是它作为提案时的建议。四项各自需要一次拍板，而"契约有名分"这条理由对它们和对 `.control` 一样成立，于是没有任何一条会被单独挑出来删；用户 2026-10-26 把拍板权收成一句话，这个备选随之出局。
- **保留 `Kind.alignment`、只改它那条注释。** 这是 [explanatory-prose-never-unfolded](2026-10-18-explanatory-prose-never-unfolded.md) 当初的选择：那条记录在 :35 明确保留这个 case，并在 :82 否掉了"删掉 `Kind.alignment`"，理由是删它会让缺席断言失去主语。**本记录取代那条决定**——那条注释说的其实是真话（见下一节第一条），而用户这次选择删。取舍与补偿都写在 `## Consequences` 里，不是当作没看见。

## Consequences

- **`banner-alignment` 的缺席断言不是废断言，是一条刻意留下的绊线。** SessionHeaderUITests.swift (`Remote/UITests/SessionHeaderUITests.swift`, retired):265 有 `for kind in ["alignment", "notice"]`，它读的 identifier 是字符串插值出来的 `banner-\(kind)`，所以 `grep 'banner-alignment'` 看不见这处引用——`DSBanner` 里那条被当作"假注释"的说明（落地前 :1092-1096）在那个意义上**是真话**：UI 测试确实拿这个名字做缺席断言，只是拼法是插值拼出来的。`.alignment` 删掉之后，数组里那一项仍然**保留**，理由与本文件上方 `session-threads` / `session-jobs` 那两条一致：那是绊线——kind 若被加回来，一条测试会红，而不是横幅悄悄回来。数组旁已经写明这层意图，免得下一个人按「名字不存在了」再把它删一次。
- 删掉 case 之后，将来要给状态条或审批卡加玻璃，必须显式加一个 case，并把契约那一节一起改回来。这正是想要的：违规要变成一次显式动作。
- `DS` 里不再有"退出曲线"这个名字。今天的退出由 `dsBannerTransition`（`AnyTransition.move(edge: .top).combined(with: .opacity)`）表达；与它并列过的 `dsCardTransition` 在 2026-11-01 随两张卡改成底部 sheet 失去全部调用点，已一并删除（见 [等你的卡从底部升起](../feature/2026-11-01-waiting-cards-rise-from-the-bottom.md)），读代码的人仍找得到退出路径，只是它不再叫 `DS.Motion.exit`；契约 §4.3 的退出列本来就写的是"反向回到同一上沿"，与代码一致，所以那一节不动。
- 两枚令牌、`widthClass`、`Radius.sheet`、`Space.contentInset` 的删除都不可见：没有人读过它们，没有截图能证明它们消失，验收只能靠 grep。**App 未编译验证**：同一工作树有别的会话在改 `ComposerControls.swift`，`xcodebuild` 既慢又会把别人的半成品一起算进结果。改动的性质是删除声明与 switch 分支，没有新增符号。
- `DSColor.warningField` 删掉后，两份历史调色板记录（[2026-10-18 品牌蓝重录](../feature/2026-10-18-brand-blue-reskin.md)、[2026-10-18 浅蓝/白重录](../feature/2026-10-18-whale-light-blue-reskin.md)）的对比度表里仍有一行叫 `warningField`。那不是代码引用，是当时量过的历史数值，按"不改写历史"原样留着。
- [2026-10-18 会话头与后台任务](../feature/2026-10-18-ios-session-header-and-background-jobs.md):38 里"一条前缘 `DS.Space.contentInset`"这句，现在指的是 `DS.Metric.contentInset`——那处布局一直读的是 `Metric`。记录的正文没有跟着改，理由同上：它在这次授权的文件范围之外。
- 验收（实跑输出见本轮交付报告）：`grep -rn 'glyphMicro\|badgeCount\|DS.Metric.widthClass\|DS.Motion.exit\|DS.Radius.sheet\|DS.Space.contentInset\|banner-alignment' Remote/ docs/` 为 0（范围取 `Remote/` 下的全部源码目录与 `docs/*.md`：`Remote/build/` 是别的会话留下的 36 GB 派生数据，直接 `grep -rn Remote/` 会去扫它；`docs/evidence/` 是历史证据二进制，不在改写范围内）；`warningField` 为 0；`DesignSystem.swift` 里 `DSGlassRole` 只剩 `.control` 与 `.composer` 两个 case；契约不再点名被删的档位，且有一处指向本记录的链接；`make structure` 绿。
