# Agent Note: Chinese ships as one runtime-keyed table, and the design system learned to carry keys

Status: implemented

## Problem

界面文案全部写在 Swift 源码里，一条本地化都没有：`NSLocalizedString` 与 `String(localized:)` 在全仓
出现 0 次，`App/` 下 66 个文件、429 处 `Text("…")` 字面量、93 处 `Label` 字面量。要出简体中文并按
系统语言自动切换，缺的不是翻译，是**让每一条可见文案有一个运行期真的会去查的键**。

两个陷阱在动手前不成立、动手后才被证据推翻：

1. **项目自带的抽取器不可信。** `xcodebuild -exportLocalizations` 在 Xcode 27.1 上根本不编译源码
   （339 行日志里 `SwiftCompile|CompileC|Ld` 命中 0 行，7 秒直达 `Extracting strings from code`），
   即使把 `-derivedDataPath` 换到全新目录，结果仍是同一份 122 条键、`added=0 removed=0`。它抽不全
   `Button(_:)`、`.alert(_:)`、部分 `TextField(_:)`/`Section(_:)` 这些形式。真管道是让编译器自己抽：
   `xcodebuild build … SWIFT_EMIT_LOC_STRINGS=YES`（项目本身没设这个开关），App 目标产出 135 个
   `stringsdata`，键数从 122 涨到 **411**。
2. **抽取形不是运行期形。** SwiftUI 的 `LocalizedStringKey` 对 Int 插值生成的是 `%lld`，而抽取器一路
   写 `%@`：`Text("Attempt \(n)")` 的运行期键是 `Attempt %lld`。照抽取形建表会**静默不生效**——不崩、
   不报错，就是不翻译。`stringsdata` 里存的才是运行期形（原样 `"key": "Attempt %lld"`），这一点由
   探针与编译器输出双向确认，59 条插值键逐条有参数类型。

## Decision

- **一张表，键就是英文原文的运行期形。** `Remote/App/zh-Hans.lproj/Localizable.strings`，UTF-8、
  字节序、单段注释。英文环境没有这张表就回落源码原文，所以英文零成本；中文环境查表。没有建
  `en.lproj`：开发语言是英文，原文在源码里，再放一份英文表等于同一句话有两个家。
- **没有用 String Catalog。** `.xcstrings` 的 knownRegions 与文件类型要落到 XcodeGen 生成侧，而本工程的
  `project.yml` 刻意只保留 `developmentLanguage`（XcodeGen 从 `.lproj` 目录推导 knownRegions，写
  `knownRegions` 会被静默忽略）。`.lproj` + 运行期键与既有 `AppShortcuts.strings`/`InfoPlist.strings`
  同一套机制，工程生成侧一行不用改。
- **没有用语义化 key。** 400 多处调用点若改成 `settings.title` 这种键，英文原文与键就要双份维护，而
  这个 App 的文案本身就是给人读的英文句子。代价是键里带格式符，收益是调用点零改动、diff 里看得见原文。
- **设计系统学会携带键。** 组件原本用 `String` 形参接文案，字面量进去是 verbatim，查表永远不命中。
  设计系统组件按 SwiftUI 自己的先例改造（最终共 20 处重载、覆盖 12 个类型）：`LocalizedStringKey` 版优选，`StringProtocol` 版打
  `@_disfavoredOverload`（SDK `SwiftUI.swiftinterface` 里 `accessibilityLabel` 等 30 处同构）。这一条有
  探针矩阵证明：具体 `String` 形参永远赢字面量，disfavour 只能整条重载生效，**混合实参（一个字面量 +
  一个宿主变量）一律落 verbatim**，只能逐个显式包 `String(localized:)`。
- **套件不本地化，桥接在 App 侧。** `RemoteKit` 一行未改：它的展示词（`ToolKind.label`、
  `BoardColumn.title`、`LinkState.label` 等）是英文原文即键，在 App 的绘制点过
  `NSLocalizedString(值, comment: "")`；代入格式串前也要过，否则出现「没有 backlog 卡片」这种混排。
- **时间层同样在 App 侧。** 套件的 `RelativeTime.english` 把 locale 钉在 `en_US`（包内有文档的决定、
  测试以英文断言），所以 App 新增唯一入口 `DSRelativeTime`，23 个相对时间与 3 个绝对时刻绘制点改走它，
  包与测试都不动。它的 locale 取 `Bundle.main.preferredLocalizations.first`（这个进程实际解析到的语言），
  见下面的修复轮。
- **不译的东西写成判据而不是手感**：宿主下发内容、日志与诊断行、`accessibilityIdentifier`、产品名与
  单位、以及同一个属性同时喂日志因而翻译会改坏日志的（`LinkState.label` 的 `retrying` / `failed: 原因`）。
  这里有一条被实测推翻的判断：`expanded`/`collapsed`/`Shown`/`Hidden` 曾按「UI 测试断言的程序化状态值」
  排除，但 `accessibilityValue` 的 `LocalizedStringKey` 版在 SDK 里不是 disfavored，`swiftc -dump-ast`
  实测裸字面量与三元都绑到它——它们本来就在查表，只是靠编译器挑重载而不是源码写明。收尾时把 11 处改成
  显式 `String(localized:)`，行为不变、可读性变了。**判断「某个值不会被翻译」要以 AST 为准，不能靠形状猜。**
- **UI 测试钉英文。** 448 处断言用英文标签直查（`app.buttons["Tasks"]`），系统语言一变就失配——而真机
  本来就是中文系统（`AuditRegressionUITests` 早在同时匹配「允许」「好」）。`UITestSupport` 加了
  `XCUIApplication.whale()` 工厂，`-AppleLanguages (en)` 与 `-AppleLocale en_US` 只作用于被测进程，
  38 处构造点（分布在 21 个用例文件）全部改走它，HEAD 里只剩工厂内部一处 `XCUIApplication()`，
  一条断言都没改。

## Alternatives considered

- **String Catalog（`Localizable.xcstrings`）**：单文件多语言、Xcode 构建期编译，看起来更现代。否掉的理由是
  它要落到 XcodeGen 生成侧——本工程的 `knownRegions` 由 `.lproj` 目录推导、写配置会被静默忽略，改它等于
  把工程生成链也拖进来；而 `.lproj` 与既有两张表同机制，工程侧一行不用改。
- **语义化 key（`settings.title`）**：键与文案解耦、改文案不动键。否掉的理由是 400 多处调用点的英文原文
  与键要双份维护，而这个 App 的文案本身就是给人读的句子，diff 里看得见原文比看得见编号有用。
- **把远程套件也本地化（SwiftPM resources + `Bundle.module`）**：看起来最干净。否掉的理由是它要给包加
  `defaultLocalization`、资源 bundle 与查表路径，包的测试面跟着变；而套件的展示词是有限的一批固定
  词，在 App 的绘制点桥接一行即可，包一行不动。
- **让设计系统继续只用 `String` 形参**：改动面最小。否掉的理由是字面量进 `String` 形参就是 verbatim，空态、
  列表行、横幅这一大片会永远是英文——那不是「范围小」，是漏。
- **改 448 处 UI 断言改用 `accessibilityIdentifier`**：与语言彻底解耦，是长期正确的事。否掉的理由是它要改
  22 个用例文件、且会把「这条用例在看什么」从可读标签变成编号；本轮钉英文（`-AppleLanguages (en)`）是
  等价收益、一处改动。将来重构断言时可以再回来。
- **翻译 `LinkState.label` 的 `retrying` / `failed: 原因`**：能让状态条全中文。否掉的理由是这个属性同时喂
  LINK 日志，翻译会把日志一起改成中文——用户读到的收益小于排障成本的增加。

## Consequences

- 表最终 **1086 条**：411 条编译器抽出的运行期键 + 各轮补译与追加 + 验收返修轮补的 17 条。每一条都有
  来源（片段、TSV 或收敛轮的点位表），合并脚本可复跑，任一条不过即非零退出。
- **判「孤儿键」要先知道抽取器的脾气**：编译器（`SWIFT_EMIT_LOC_STRINGS`）只抽 `String(localized:)` 与
  SwiftUI 局部化字面量，**不抽 `NSLocalizedString` 的实参**。所以表里那批为套件展示词桥接出来的键
  （`Backlog`/`Todo`/`Free`/weekday 等）在抽取差集里必然显示为「表里有、编译器没抽到」——那是机制，
  不是孤儿。真正的缺键判据只有一条：**抽取出来而表里没有**。按这条判据，App 侧缺键收敛到 0（唯一
  残留是空键 `""`，表里有意不收）。
- 运行期形是硬约束，已钉在会话事实里：`%@ %@` 这种「一键多调用点」要拆成 `%lld %@` 与 `%@ %@` 两条，
  值侧格式符必须与键侧同类型、多参数必须位置化（`%1$lld`、`%2$@`），否则中文语序无处安放。
- 顺带修掉一个真缺陷：`SettingsView.pushState` 被本地化后，`if pushState == "Off"` 变成拿译文比英文
  原文，那条「去 iOS 设置里允许通知」的脚注永远不会出现；改问 store 后恢复。**任何「拿展示字符串做
  比较」的地方在本地化后都是定时炸弹**，本轮只抓到这一处。
- 设计系统现在有两套入口（key / verbatim），混合实参是已知的坑：新写屏幕时把字面量与变量分开传，
  不要把两者塞进同一个初始化器。

## What this does not do

- 不覆盖 App Intents 的元数据语言声明——41 条 App Intents 键的源码本来就是中文（Siri 短语），本轮做
  恒等承接，改写会与 `AppShortcuts.strings` 里内嵌的同一字面量脱钩。
- 三个 bundle 三张表，**不共享**：主 App 1087 条、`Widgets/zh-Hans.lproj/Localizable.strings` 32 条、
  `ShareExtension/zh-Hans.lproj/Localizable.strings` 31 条。扩展是独立 bundle，主 App 的表它看不到；
  两条扩展的表由 `xcodegen generate` 扫进各自的 Resources 阶段。
- 一条会骗过构建的坑：**lproj 目录名必须带 `.lproj` 后缀**。不带后缀时 XcodeGen 把目录当普通 PBXGroup，
  资源被拷到 `.appex` 根部——构建照样 exit 0、`plutil -lint` 也过，但 Foundation 运行期只查
  `<lang>.lproj/Localizable.strings`，那张表等于不存在。改完必须 `ls` 产物里的 `.appex` 确认目录名带后缀。
- 套件侧不再有「同一属性既喂界面又喂日志」的混用：`LinkState` 拆出 `word`（界面用，7 个单值词）与 `label`
  （日志用，带尝试次数与原因）；Live Activity 玻璃上的 phase 词与卡角计数行改成**可注入取词闭包**，默认值
  与旧行为逐字相同，套件源码里仍然没有一句本地化调用——中文由 Widget 侧注入 `NSLocalizedString` 桥接。
  两条接缝各有自己的记录：`2026-11-01-live-activity-phase-word-seam.md`、
  `2026-11-01-live-activity-corner-count-seam.md`。
- 不做应用内语言开关：语言跟系统走，Apple 的按 App 设置语言是系统能力，不需要 App 自己再放一枚开关。
- 不翻译日志、诊断与宿主下发内容，也不翻译 `LinkState.label` 的两条格式化态与 `Free`/`Plus`/`Pro`——
  收敛轮签字的 19 项不修清单在 `Remote/build/i18n/d5-report.md` 第 8 节（build/ 不入库，取舍已写在本
  节）。

## 修复轮（真机取证之后）

真机与 Duo 取证（`docs/evidence/2026-11-02-i18n/README.md`）暴露四处，逐条修在这里：

1. **`DSRelativeTime` 的 locale 曾钉 `zh_Hans`**：唯一入口的「一处决定」被写成常量，于是英文设备上
   所有相对时间都是中文（`14小时前`）。locale 改为 `Bundle.main.preferredLocalizations.first`：那是
   这个进程**实际解析到**的语言，和每一条查表同一个解析结果。不能用 `Locale.current`——它是系统区域，
   系统中文 + App 被 `-AppleLanguages (en)` 钉成英文时它仍答中文。
2. **`dsRootBar(_ title: String, …)` 的形参是 `String`**：六个调用点的字面量在调用点就定型成 `String`，
   `DSRootTitle` 的 `Text(text)` 命中 verbatim 重载，四个一级页标题因此永远不查表。形参改
   `LocalizedStringKey`。教训在设计系统层面：接文案的形参漏一个 key 形参，就漏一屏。
3. **套件的英文句子要在绘制点过表**：`PlanSummary.title` 与 `BillingError.notSignedIn.errorDescription`
   是英文原文即键，`NSLocalizedString` 在 App 的绘制点上做。`DSFailure` 的拆句必须**先拆后翻**：
   整句先翻会丢掉中文里的两行结构（切分规则是英文的 `". "` + 大写）。
4. **`WorkCardRow.columnWord` 漏了桥接**：卡片徽标走 `DSStatusDot(label:)`（verbatim 出口），列名来自
   `BoardColumn.title`；同文件的 `hostWord` 早就过了 `NSLocalizedString`，只有这一处没过。

同一缺陷的第二、第三、第四个绘制点后来也都收了：`TaskDetailView.swift:179`（`DSStatusDot` 的列名）、
`SquadDetailView.swift:416`（`run.status.word`）、`Team/TeamRows.swift:14`（`issue.statusLabel`）、
`Team/TeamIssueDetailView.swift:470`（`column.title`）。修法都是同一条：套件展示词在绘制点先过
`NSLocalizedString`，宿主下发的兜底值仍 verbatim。收尾时还处理了一类形状相同的漏：无障碍朗读拼串里直接
追加的裸英文字面量（13 处）。

另有一条边界值得写下来：诊断字段名（`traffic`、`grouping: %@`、`sorting: %@`、`file picker: %@`、
`rows=%lld atTail=%lld`）进了表，因为它们的绘制点是给用户看的筛选摘要与调试探针，而 `rows=…` 那条还被
UI 用例按 label 读取——所以那条的值只允许补位置化标记，不得意译。真正的日志与诊断行（`log.write`、
`note()`、`NAV`/`AUTO` 输出）一律不进表。

## 这一轮踩到的坑（按被坑的先后）

1. **项目自带的抽取器不可信。** `xcodebuild -exportLocalizations` 在 Xcode 27.1 上根本不编译：
   339 行日志里 `SwiftCompile|CompileC|Ld` 命中 0 行，7 秒直达 `Extracting strings from code`；
   换全新派生目录仍是 122 条、`added=0 removed=0`。它抽不全 `Button(_:)`、`.alert(_:)`、
   部分 `TextField(_:)`/`Section(_:)`。真管道是 `SWIFT_EMIT_LOC_STRINGS=YES` 让编译器产
   stringsdata。**判定抽取是否完整的办法只有一种：拿静态扫描的站点集合去对差集。**
2. **抽取形不是运行期形。** 抽取器把 Int 插值写成 `%@`，而 `LocalizedStringKey` 运行期是
   `%lld`。照抽取形建表**不崩、不报错、就是不翻译**。`stringsdata` 里存的才是运行期形。
3. **`NSLocalizedString` 的实参不会被抽取。** 所以「表里有、抽取没有」的那 172 条不是孤儿，
   而是桥接键；真正的缺键判据只有一条：**抽出来而表里没有**。
4. **`String` 形参恒 verbatim。** `Text("…")` 之所以会自动查表，是因为它接的是
   `LocalizedStringKey`。设计系统组件用 `String` 接文案时，字面量进去一律原样画出。
   `_disfavoredOverload` 是唯一能让字面量回到 key 路径的手段（SDK 里 `accessibilityLabel` 等
   30 处同构），而它**只能整条重载生效**：一个字面量 + 一个变量的混合实参一律落 verbatim，
   必须逐个显式包 `String(localized:)`。
5. **`accessibilityLabel` / `accessibilityValue` 绑的是 `LocalizedStringKey`，不是程序化取值。**
   这轮一开始按「程序化状态值」把 `expanded`/`collapsed`/`Shown`/`Hidden` 排除在外，
   后来用 `swiftc -typecheck -dump-ast` 实测发现它们本来就在查表。**判「某个值不会被翻译」
   必须以 AST 为准，不能靠形状猜。**
6. **lproj 目录名必须带 `.lproj` 后缀。** 扩展里尤其容易骗过构建：不带后缀时 XcodeGen 把目录
   当普通 PBXGroup，资源被拷到 `.appex` 根部，**构建 exit 0、`plutil` 也过**，但 Foundation
   运行期只查 `<lang>.lproj/Localizable.strings`，那张表等于不存在。改完必须 `ls` 产物里的
   `.appex` 确认目录名。
7. **扩展看不到主 App 的表。** 三个 bundle 三张表（1087→1092 / 32 / 31）。把主表的值抄进扩展表
   时，同键同值不是可以省掉的工作，而是这条机制的唯一保障。
8. **钉住 locale 的格式化会跟着语言一起错。** `RelativeTime.english` 把 locale 固定成 `en_US`，
   于是中文界面上是英文时间；而修的时候**不能用 `Locale.current`**——那是系统区域，
   系统中文 + App 被 `-AppleLanguages (en)` 钉成英文时它仍答中文。要用
   `Bundle.main.preferredLocalizations.first`，那才是这个进程实际解析到的语言。
9. **拿展示字符串做比较的地方，本地化后是定时炸弹。** `SettingsView` 的
   `if pushState == "Off"` 在值变中文后永远不成立，那条脚注再也不出现。这轮只抓到这一处，
   以后凡是 `==` 比展示文案的地方都要改成问数据源。
10. **量中文宽度要按 1.00 em 上界。** macOS 上 CJK 落 `.PingFangUITextSC`（0.992 em/字），
    iOS 的 PingFang SC 是 1.00 em；直接取 macOS 实测值会低估约 0.8%。判截断要按上界，
   并且先拿仓库里既有的英文读数对表（这轮用 `"Nothing running"@15 = 110.14` 等三条自校验过）。

## 证据

- 键集与运行期形：`Remote/build/i18n/full/`（`keys-full.tsv` 411 行九列、`runtime-keys-full.tsv` 59 行、
  `report.md` 含命令账本与 `stringsdata` 原样片段）。
- 归一与合并：`Remote/build/i18n/merge/`、`final/`、`zh/`、`zh2/`、`zh3/`（片段与可复跑脚本）。
- 真机双语截图：`docs/evidence/2026-11-02-i18n/`。
