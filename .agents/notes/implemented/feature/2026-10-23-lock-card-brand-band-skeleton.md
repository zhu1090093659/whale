# Agent Note: 锁屏卡照交易软件的读法排成两段，玻璃只上一色

Status: implemented

## Problem

上一轮把锁屏卡从"通知的排法"改成了"系统卡片的读法"（[live-card-reads-like-a-system-card](2026-10-22-live-card-reads-like-a-system-card.md)），但那张脸仍然只有一列文字：28pt 的 App 图标竖着跨在会话行的左侧，计数行压在名字上方，角落计时与名字行抢同一行宽。宝宝拿同花顺的委托股行情卡做参照，要求"玻璃材质和布局一起优化"。

查证把"玻璃"这一半划成了能力边界：iOS 上 `widgetTexture(.glass)` 是 visionOS 26 专属，卡内加 `glassEffect` 在真机画成空白并已回滚（同一条记录）；platter 唯一的旋钮是 `activityBackgroundTint(_:)`（iPhoneOS27.1 SDK `WidgetKit.swiftinterface:1335-1336`，`extension SwiftUICore::View`，iOS 16+），它只能给系统材质上色，变不出自绘的透明层与渐变边。能抄的是骨架：两段、一个值、一个语义色。

同花顺那张卡真正强的地方是结构：品牌行（logo + 品名 + 右侧卡片性质）压一行，数据行（名称 + 中间图形 + 右对齐的大数 + 涨跌幅）压一行，中间没有任何分隔装饰。我们这张脸缺的正是这三样——没有品牌行，计数行与行状态各说一半，最响的是一个 13pt 灰字状态词。

## Decision

**一、两段骨架，一条左轨。** 品牌行在上（18pt 连续圆角标记、半径 5、6pt 间隙、`Whale` 13pt semibold 次要色），会话行列表在下，两段共用同一条左轨（内距由这张脸自己出：`horizontalPadding` 15、`verticalPadding` 17，见第九条与 [SessionActivityLockCard.swift](../../../../ios/Sources/RemoteKit/SessionActivityLockCard.swift)）。原来 28pt、跨两行文字的 App 图标撤掉：它让名字所在的整列缩进 38pt，而多会话卡的长中文名已经顶到角落限定词；28pt 图标在 3x 屏上是否仍清楚，本就是上一轮留下的未证明项。

**二、角落槽位合成一个枚举。** `SessionActivityLockFacts.Corner` 三形状：`timer(since:)`（单会话，15pt 等宽次要色，系统驱动不自己 tick）、`count(line:emphasised:)`（两个会话起，11pt 次要色，有等待时只加粗不换字号）、`asOf(_:)`（卡变旧，只留时间戳）。旧版是两格——计数行在上、角落计时在下——两个数字在同一张脸上回答不同问题；而多会话卡里的计时只属于被选中的那个会话，读起来像在给第一行计时。阈值仍只在 `countLine` 一处（与灵动岛紧凑槽同源）。`Corner.none` 与"零行"守卫没有落地：`cardRows` 永远合成至少一行，那是不可达分支。

**三、玻璃只上一色。** `activityBackgroundTint` 接在 content 闭包的根视图上（`SessionActivityWidget.swift`），颜色由 `SessionActivityLockTint` 的品牌蓝 `#4176E6` 与两档 alpha（浅色 0.08、深色 0.16）组装；绘制层一个背景都不画，卡内仍无描边、无分隔线——结构只由 6（段）/8（行）/2（行内）三个间距表达。这是同一件事的第三次：材质归系统，App 只买得到颜色。

**四、问题块标题改主文本槽。** 它和状态行原本同为 13pt 次要色，读成一句话的连续三行，而它恰恰是全卡唯一要求人动手的那一行。改成 `.primary`、字号与重量不动（像素采样：墨色 `(128,128,128)` → `(39,39,39)`，与行名同值；卡片高度 162.00pt 前后不变）。

**五、三档预算与重量纪律不动。** `{11, 13, 15}` 各一职：15 行名与计时、13 品牌名与行状态与问题块、11 计数与 As of。计时从 15 semibold 降到 15 regular：角落同字号再加粗，行名就不再是唯一的第一眼。

**六、三个锁屏 accessory 改读卡的三档。** 新增 `LockAccessoryMetrics` 直接引用 `SessionActivityLockMetrics`：圆环计数 22 → 15、环内时间戳 9 → 11、矩形行名 `.caption2` → 13、状态与 As of → 11。原来 22/9 是本面自造的第四、第五档；一面一档，卡上改数三面同时跟。inline 一行内已带 "as of"、本身不写字号，无需改动；"说 running 必须说 as of" 三面都未放宽（[WhaleLockWidget.swift](../../../../ios/Widgets/WhaleLockWidget.swift)）。

**七、灵动岛两个 bay 改读同一个 `Corner`。** expanded 与 compact 原先各自用 `isStale` + `runningListThreshold` 重新判一次"角落放什么"，现在只决定自己的字号，限定词由事实层给：一个语义角色只有一处契约。minimal 仍只画一个 14pt 图标（测试断言该区无 `Text(`），inline 与矩形措辞未动。

**八、线上一个字没改。** 这是纯客户端呈现变更：没有新键、没有新能力名、`hello.r.minor` 不动，[protocol-v1](../../../../docs/protocol-v1.md) §30 的 `rows` 形状与四词表照旧，桥侧不需要跟进。

**九、内距按真机实测重定。** 宝宝在真机锁屏上把这张卡和同花顺那张并排拍了张图，判词是「边距控制的很差」。同一张截图（1206×1124、3x、402pt 屏）上量出来的四个数（pt，基准是卡框：左缘 13.7、右缘 387.7）：同花顺左 18.3 / 右 18.7 / 上 20.3 / 下 22.4；我们左 3.0 / 右 33.7 / 上 9.0 / 下 11.7。于是 `horizontalPadding` 0→15、`verticalPadding` 10→17；离屏三种提议（402 / `.infinity` / `nil`）下墨迹实测 15.0 / 16.0 / 17.67 / 17.67，行距 6/2/8 一个没动（墨迹次序仍是 6.33、8.67 < 9.33 < 12.0）。

右边那 33.7pt 的成因判定为「内容按理想宽度绘制」：有限提议被精确填满（402/374/368 逐个验证过），无界与未指定提议下这张脸回答自己的理想宽度，platter 随后按全宽画、把内容靠左放——真机内容宽 ≈338.6 就是这么来的。竞争假设「`Text(timerInterval:)` 在 64pt 盒子里没真正右对齐」被离屏否掉：三种提议下它的墨迹右缘始终贴着内容自身右缘（1.33pt 字形边距），盒子本体在 `nil` / 64 / `.infinity` 下报 54.67 / 64 / 64pt。宽度护栏因此一行未改——有限提议下它本来就会填满。

## Alternatives considered

**卡内 `glassEffect` / `widgetTexture(.glass)` / 自绘背景层。** 落选，且是实测过的落选：前者真机画成空白、后者在 iOS 上不存在（visionOS 专属）。系统 platter 已经是材质，再叠一层是二次模糊，也正是白卡的来源。

**照抄同花顺那道青色渐变描边。** 落选：那张卡的边缘是它自己画的一层，我们这张脸的边缘由系统画；在系统圆角里再套一个描边圆角，且离屏通道看不见材质，没有证据能说明它在玻璃上不脏。

**保留 28pt 跨行图标，只对齐右侧。** 落选：那是通知的读法，留着就要继续付 38pt 的列宽；而这张卡的内容是会话名。

**把耗时做成同花顺那样的巨大数字。** 落选：卡的内容是"哪个会话"，数字只是陪伴，宝宝裁决名字是唯一第一眼；而且每行的时间键 `rows` 里没有（只有 name/status/phase），要做就得给协议 §30 加键并等桥侧跟进。

**计时常驻角落、计数回到列表上方。** 落选：两个数字又在同一张脸上；且多会话时计时归属含糊。

**品牌行用 `.firstTextBaseline` 对齐。** 落选：实测整卡高度 18.00 → 21.00pt，标记的顶边压到字帽之上，读起来是图形而非同一行的标头。

**选项之间用中点分隔。** 落选：标点承担结构（KFL L4），而且同一个点在计数行里表示"连接两个数"，两处同形不同义。

**让 accessory 保留自造的 22/9 两档。** 落选：那是第四、第五档；锁屏上换一个控件就要重学一次字号。

**让宽度护栏改报全宽（`.frame(maxWidth: .infinity)`）。** 落选，而且已经实测过两次：无界提议下它会回答 `+inf`，整张卡摊成无限宽——2026-10-22 的白卡与这次的 `lock-size +infx74` 是同一条。

**改计时盒去对齐那 33.7pt。** 落选：离屏三种提议都证明计时本来就贴着内容右缘，那 33.7 是整块内容没填满 platter，不是盒内对齐；改盒子等于修一个不存在的问题。

**内距继续交给 platter（保持 0）。** 落选：真机量出来只有 3.0pt，对方 18.3pt——「系统会内缩」是上一轮从离屏推出来的，从来没有真机证据。

**给 accessory 的字号包 `@ScaledMetric`。** 本轮未取：卡的四个面本来就是固定点值档，先让三面一致；代价写在下面，回退路径也在下面。

## Consequences

- 证据（离屏 `ImageRenderer`，402pt 宽、3x；harness 在仓外一次性使用，未提交）：单会话（`docs/evidence/2026-10-23/live-card-single-session.png`） 96.00pt、两会话（一 waiting）（`docs/evidence/2026-10-23/live-card-multi-session.png`） 140.00pt、旧卡（`docs/evidence/2026-10-23/live-card-stale.png`） 104.00pt、有问题的会话（`docs/evidence/2026-10-23/live-card-question.png`） 176.00pt（第九条定下内距后重渲的一批，四张都比改前高 14pt，即上下各多 7）。离屏拿不到 `WhaleBadge` 资源，图里的标记是 18pt、半径 5 的占位方块：几何是真的，像素不是真图；图里那层浅灰场与白卡底板是 harness 的装饰、不参与布局（去掉底板墨迹数字一模一样），只为让内边距看得出来。
- 实测护栏：把开始时间设成 9000 小时前，计时的墨迹只占 340.33–400.33pt（`clockWidth` 64 内被截断为 "9089:1…"），卡片宽度仍是 402pt；20 字簇的名字墨迹止于 309.33pt，与角落里那条带不相撞。
- `cd Remote && xcrun swift test` → 980 examples / 131 suites passed；`make structure` 通过。断言改写与新增：三档分工与整张数值表、`Corner` 三形状与"一个槽只放一个限定词"、品牌行常量与 `mark` 18、tint 五个令牌与"卡内不出现 `.glassEffect(`"、`widget` 里 `runningListThreshold` 出现 0 次、三个 accessory 只用卡的三档、`theFacesWriteNoSizeOfTheirOwn` 扩到锁屏 widget。既有断言（四词表校验、stale 不留声明、行上限 3）一条未放宽。
- **已接受的取舍（无障碍）**：矩形 accessory 原来用的 `.caption2` 与圆环的 `.title2` 是会随系统字号缩放的语义样式，换成固定 11/13 之后这三个面不再随 Dynamic Type 缩放。接受的理由是"一面一档、卡面本来固定点值"，回退路径是把 `LockAccessoryMetrics` 的三档各包一层 `@ScaledMetric(relativeTo:)`，届时三条源码扫描断言要同步。
- **未证明**：真机 platter 上的材质观感与 tint 的实际色（浅色/深色都没有渲染证据）；着色玻璃上 `.primary`/`.secondary` 的对比度；计时的系统更新行为（离屏只有静态帧）；375pt 窄屏（本机做不出）；矩形里 13pt 行名的截断与圆环里 15pt 计数的可读性；Dynamic Type 大字号；VoiceOver 实听；KFL `scan` 通道对 Swift 0 覆盖（不解析 Swift，0 findings 不算通过），判断面规则（A1/A2/H2/C6）无独立评审者。
- 后续：锁屏观感要人眼——真机装包后由宝宝解锁前看一眼；tint 若在深色下偏脏，只需改 `SessionActivityLockTint.darkAlpha` 一个数。
