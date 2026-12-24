# Agent Note: 名册小组件换成实况卡那套读法，只留一处品牌节拍

Status: implemented

## Problem

宝宝在真机主屏上指着名册卡说「这个小组件感觉还是没什么特色呀，UI 也丑」。我按 KFL 把这句话在 3x 截图上拆成数字（pt，相对卡顶；卡 346.7×162.7，系统内容盒 130.7）：

- 九行文字的墨迹高度全在 9.7–10.3pt，只有 caption(12)/caption2(11) 两档 —— 没有第一眼（H1/H2）；
- 行内两行之间 5.6–6.0pt，比行与行之间的 4.3–4.4pt 更宽 —— 就近原则反了，六行读成一段（H3）；
- 卡上没有任何品牌色与标记，只有系统灰（C1/C6）；
- 工作区机器串 `iphone_remote_use_dsh` 重复三遍，占掉每行第二行约六成宽度（H7 的内容缺陷）；
- 最后一行到 `As of` 之间空 15.4pt、`As of` 之下再空 18.4pt，163pt 卡里 34pt（21%）是死空；
- 视图里 `spacing: 3 / 4 / 1` 是裸数字（R4）。

## Decision

**一、三档与实况卡同源，令牌只有一个家。** 新增 `WidgetRosterMetrics`（[WidgetRoster.swift](../../../../ios/Sources/RemoteKit/WidgetRoster.swift)）：`summary` 15、`name` 13、`status` 11 全部**引用** `SessionActivityLockMetrics` 的既有令牌，不抄数值；节奏里 `dotSpacing` / `headerSpacing` / `lineSpacing` 也复用同角色令牌。视图里零裸字号、零裸行数。

**二、行改成单行，这一刀同时治了就近反转。** 行 = 固定点槽 + 会话名（13 semibold）+ 弹性空隙 + 状态词（11 次要色）；工作区字段与它前面的中点一并消失。旧结构里「行内两行」比「行与行」更松，是因为每行占两行；单行之后 `lineSpacing` 只服务 small 头部，`rowSpacing` 5 是行间唯一的间距，`headerSpacing` 6 与 `footerSpacing` 8 在它之上——阶梯变成 5 < 6 < 8。

**三、点槽恒宽，所有名字落一条左轨。** running 行画 6pt 品牌蓝圆点，非 running 行画同尺寸空槽（`Color.clear`）。不留槽就等于把 idle 的名字左移 12pt，落回两条轨（A1/A2），也让状态变化挪动邻居（A4）。

**四、一处强调。** 全卡唯一的颜色是那个 6pt 点（品牌蓝 `#4176E6`，与实况卡的 tint 同源），文字只走 label / secondary 两个槽。

**五、行数是算出来的，不是挑的。** 盒高 = `cardHeight` 162.7 − 2 × `cardInset` 16 = 130.7。medium：18 + 6 + (4×16 + 3×5) + 8 + 14 = **125.0 ≤ 130.7**，第 5 行要 146.0 ⇒ 天花板 4；small：36 + 6 + (2×16 + 5) + 8 + 14 = **101.0**，算术天花板其实是 3，用户拍板取 2 —— 「天花板 3 / 取 2」两者都写进测试，没有藏。视图只问 `WidgetRoster.rowLimit(for:)`，自己不认识 4 与 2。

**六、small 面只说一个子句。** 完整摘要「2 running · 1 waiting」在 15pt 下宽 139.38pt，而 small 内容宽约 123pt —— 必截（A4）。`WidgetCopy.compactCounts` 让方形卡只说最该被看见的那个数：有人 waiting 就只说「N waiting」，否则「N running」；最宽形态「Nothing running」110.14pt，余 12.86pt。medium 内容宽 314.7pt，完整摘要照旧。

**七、锁屏矩形跟着同一套规则，但不加点。** 矩形改用 `WidgetRosterMetrics` 与 `rowLimit(for: .lockRectangle)`，不再读已删的 `row.title`。状态点**不加**：160pt 宽里「running」11pt 墨水 39.74pt，名字列今天 108.26pt，加点再扣 12pt 只剩 96.26（吃掉 11.1%）；而且只在 running 行加点会让该行名字比邻行右移 12pt。判定写进源码注释与扫描断言，谁要加点先回答宽度算术。

**八、删字段比留字段更安全。** `WidgetRow` 的 `title` 与 `workspaceShort` 一起删除：视图只能画行里有的东西，留着字段就是给下一轮留一条「再长出第二行」的路。

## Alternatives considered

**把「1 running」做成 26pt 大数字当第一眼（像股票卡）。** 用户否决，选了「品牌标记 + 一套字级 + 一处强调」：这张卡讲的是「哪几件事」，不是「几个数字」。

**纯系统风，只修层级与死空。** 落选：不留品牌标记的名册卡只是「一个列表」，而且它每天出现在主屏第一屏。

**保留工作区串但降级到 11pt。** 落选：三行同名时它不携带任何信息，却要吃掉六成行宽。

**只在会话名重复时显示工作区。** 落选：规则要用户学「什么时候有、什么时候没有」。

**small 面把摘要折进品牌行同一行。** 落选（有算术）：品牌行留给摘要只剩 61.66pt，「3 waiting」61.94 已超，「Nothing running」110.14 远超；而且折行会让 small 头部从 36 变成 18，与冻结的 `smallRows` 算术打架。

**用 `minimumScaleFactor` 把完整摘要压进 small。** 落选：那是拿字号掩盖宽度问题，也会破坏 {15,13,11} 的三档预算。

**复用 App 侧的 `DSStatusDot`。** 落选：它在 App target，widget 扩展的源阶段链不到；把点提到 RemoteKit 属另一个变更。

## Consequences

- 证据：`cd Remote && xcrun swift test` → **998 examples / 133 suites passed**；`xcodebuild -sdk iphoneos ... CODE_SIGNING_ALLOWED=NO build` → **BUILD SUCCEEDED**（含三个 widget 文件与 App target）；`make check` exit 0。新增测试：`WidgetRosterMetricsTests`（8 条，含「medium 恰好 4 行、第 5 行溢出」与「small 天花板 3 / 取 2」）、`WidgetRosterFacesTests`（源码扫描：无裸字号、行数只来自 `rowLimit`、不读已删字段、三档各自绑差事）、矩形一条与 compact 摘要三条。
- 三条新断言做过变异验证（把摘要换回完整、把行数写死 4、把名字换成 `row.id` 都会转红），不是空断言。
- **未证明**：三个面都没有渲染证据（widget 扩展无离屏通道、本机无模拟器），所有几何结论来自令牌推演与源码扫描；A1/A2 的 ≤1pt 像素对齐；深色下 6pt 品牌点与 `.fill.tertiary` 容器底的对比度；320pt 级窄屏上「Nothing running」可能差约 1pt；Dynamic Type（沿用固定点值取舍）；H2 属判断通道，无独立评审，不算 pass。
- **契约缺项（留给下一轮）**：`WidgetRosterMetrics` 没有「徽标边长」令牌（现取 `rowHeight` 16，取 18 会把 small 头部顶到 38 与冻结的 36 打架）；没有「名字↔状态词最小间隔」令牌（现借 `dotSpacing` 两侧约束）；`WhaleCopy` 缺 compact 接缝（视图暂用 `Text(verbatim:)` 包，补一行即可收口）。
- 锁屏矩形的 `contentHeight` 仍是 `nil`：没有人量过它的真实盒高，所以那一族不假装有算术，行数沿用计划 `5.2 的「前两个」。
