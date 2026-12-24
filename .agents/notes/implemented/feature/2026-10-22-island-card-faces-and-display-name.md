# Agent Note: 实况卡照系统通知排版，锁屏与灵动岛各自守住一个字号预算

Status: implemented

## Problem

锁屏卡与灵动岛连续两轮在真机上呈现出不同的形态，读下来是四个不同的问题。

1. **名字是机器串（上一轮）。** 卡面把宿主标题原样当会话名画：标题 = 首条消息的开头，里面带着绝对路径。360pt 的 platter 上被截断的恰好是路径，屏幕上留下"你是本仓 (/Users/zcl/code/iphone_re"——一个断括号加半个斜杠，有意义的四个字反而被挤走。灵动岛紧凑态只保留六个字形簇，于是它印的是"你是本仓 (/"这种更没用的东西。
2. **上一轮修完字号，这一轮又整块丢了内容。** 真机截图：锁屏卡上头像右侧是计时，"Turn finished" 在下一行，**整张卡没有名字也没有 workspace kicker**，内容只占左侧约 1/4；灵动岛展开条上只剩头像、"白煮蛋教育项"与计时，**第二行 claim 整行不见**，右侧一大段空带。上一版这两行都在，所以这是回归，不是审美。
3. **回归的根因是两条布局规则打架，不是被裁。** `Text(timerInterval:)` 提出的宽度极大，header 里又给了它 `.layoutPriority(1)`、用一个 `Spacer(minLength:)` 把它顶向右缘：计时于是吃走整条 HStack 的宽度，名字列被压到 0 宽，而计时的字形画在自己那个超宽盒子的左缘——看上去"紧贴头像"。垂直方向同理：两个 `Spacer(minLength: 6)` 与 platter 互相妥协，platter 给多少、spacer 就让多少，最后空气被压成 0（真机卡高 60-64pt）。
4. **一个面五档字号（上一轮）。** 锁屏卡同屏出现 11/12/13/14/15 五档（kicker 11、question 12、claim 13、等待态 14、name 15），破 L4 的"一个面最多三档"；灵动岛紧凑态同时有 11/12/14/15 四档。
5. **名字与 claim 之间空了 11.7pt（本轮，从 PNG 上量出来）。** 第一版把 claim 及以下放在 header 行的外面：header 的行高被 38pt 头像撑住，文字列只有约 30pt，头像多出的 8pt 全变成名字下方的空白，再叠上 bandSpacing 4。通知里标题与正文是 2-3pt 的关系，11.7pt 把一张卡读成了两张。
6. **头像被读成对齐左上角（本轮真机）。** 38pt 头像与文字列顶端对齐，视觉上它是挂在第一行上的角标，而不是这张卡的身份。一条系统通知的图标是和它右边那段话**作为一个整体**被读的，所以头像该在那一列的垂直中线上，而不是在第一行上。
7. **「要毛玻璃、现在是纯白」这句里事实与归属各占一半。** 卡面确实是纯白，但仓库里没有任何一行画这个底色（复核命令与结果见 Consequences）：锁屏实况卡的 platter 是系统组件，底色由系统给。能不能改，得先问 SDK。

## Decision

**一、显示名是 RemoteKit 的纯函数。** `SessionActivityDisplayName.display(_:workspaceShort:)`（[SessionActivity.swift](../../../../ios/Sources/RemoteKit/SessionActivity.swift)）按顺序：压缩连续空白 → 反复去掉尾部括号组（组内容是路径，也就是含斜杠/反斜杠，或者根本是空的）→ 按 `Character` 截到 20 个字形簇并加 `…`，截断后再清一次尾边 → 结果为空则依次回退到 workspace 短名、再回退到字面量 `Session`。尾部不得以 `(`、`)`、`/`、`·`、`-`、破折号或空白结尾；闭合括号是唯一例外。`SessionActivityAttributes.displayName` / `displayTitle` 是**画**的版本，`sessionName` 仍是花名册原话。

**二、锁屏卡改读成一条系统通知。** 它被读在通知中心与锁屏上，和真通知叠在一起，所以照真通知的比例排：头像 38pt、**连续圆角**（`SessionActivityCardBadge`，约四分之一边的圆角）——通知图标就是一个圆角方，圆形的 17pt badge 是灵动岛的形状，不是这张卡；头像右侧是 workspace 的短名做 11pt secondary kicker，其下是会话名 15pt semibold；计时 13pt 在**右上角**并贴右缘；claim 15pt 在下面（等待态只加 semibold，不加字号）；question/options 13pt secondary；moreRunning 11pt secondary。三档 `{11, 13, 15}`，其余靠字重与颜色。字号到 `DS` 的映射写在 [SessionActivityLockMetrics](../../../../ios/Sources/RemoteKit/SessionActivityLockCard.swift) 的注释里：11 = `DS.Typography.meta`，13 = `l2`（`.footnote`），而 15 是 `DS` 里没有的一档——`l1`/`l1Title` 是 17 的 `.body`/`.headline`，那是整宽屏上任务中心卡片标题的尺寸，360pt platter 旁边放一个 38pt 图标时太大。节奏抄 `BoardCardRow`：`DS.Space.xs`(4) 分带、`DS.Space.xxs`(2) 块内、`DS.Space.m`(12) 外圈。
**所有文字在同一列。** kicker、名字、claim、question、options、moreRunning 全在头像右侧那一个 `VStack` 里，头像只与这一列的顶端对齐。第一版把 claim 及以下放在 header 行外面，于是 38pt 头像比两行文字多出的 8pt 变成了名字下方的空白（Problem 5）；现在名字块与 claim 之间只有 `bandSpacing` 4pt。选项是 `HStack(spacing: optionSpacing = 10)` 的两个独立 `Text`，各自 `lineLimit(1)` 各自截断，**中间不放 `·`**：分隔符站在间距该站的位置，就是装饰在干结构的活（KFL L4），何况这张卡上 `·` 已经表示"workspace · 名字"。

**三、空气是固定内边距，不是 Spacer。** 垂直 padding 12pt（`DS.Space.m`），视图里没有 `Spacer`；卡根上那一层 `.frame(maxHeight: .infinity)` 只负责把整块放到 platter 的中线上（见九），它不参与「内容该多高」的协商。platter 在真机上是按内容长高的（60-64pt 正好等于上一版"头像 28 + claim + 6+6 空气"），所以卡的高度该由内容决定；两个 spacer 把"内容该多高"交给系统去谈，谈输的永远是那个不带 `layoutPriority` 的列。宁可整张卡比 platter 短一点、居中，也不要一条死带。

**四、内容铺满整宽，计时贴右。** 整张卡是 `HStack(alignment: .top)`，里面两件东西：**头像 + 唯一的文字列**这一对（内层 `HStack(alignment: .center)`，文字列（`.frame(maxWidth: .infinity, alignment: .leading)`，所有行都在这一列里，这一列自己保护自己）与计时（`.fixedSize(horizontal: true, vertical: false)`）。计时留在行顶，因为它是右上角的时间，不是这一对的同伴（见九）。计时不再有 `layoutPriority`：贪心的是 `Text(timerInterval:)`，不是它重要；给了 priority 就等于让一个宽盒子压掉名字。整张卡再套 `.frame(maxWidth: .infinity, alignment: .leading)`。

**五、岛展开态：两行落在 leading bay，trailing 右锚定。** 名字 13 semibold、claim 11 secondary、**行距 0**、垂直 padding 1；`heightBudget` 32。行距先给：harness 实测"行距 1 + padding 2"是 35pt，比预算多 3pt，而第二行不能砍——它是这条岛存在的理由。trailing bay 的计时/计数加 `.fixedSize` 再套 `.frame(maxWidth: .infinity, alignment: .trailing)`：之前它浮在 bay 的中间，右边留一大段空带，一半的"条太长"是这么来的。

**六、两张脸搬进 RemoteKit，Mac 上直接出像素。** `SessionActivityLockBody` 与 `SessionActivityIslandLines` 只吃值（[SessionActivityFaceViews.swift](../../../../ios/Sources/RemoteKit/SessionActivityFaceViews.swift)），`ActivityViewContext` 只留在 [SessionActivityWidget.swift](../../../../ios/Widgets/SessionActivityWidget.swift) 里做取值。头像做成泛型参数：widget 有自己的资源目录，仓外渲染器取不到 `WhaleBadge`，就传一个同尺寸同遮罩的占位；顺带让两张脸各留自己的遮罩（卡是圆角方，岛是圆）。仓外一个临时 SwiftPM 包用 `ImageRenderer`（3x）把锁屏 fresh/stale/waiting 与岛 130x34、160x34 渲成 PNG，并打印实测内容尺寸与墨迹包围盒。这不是一个 target，交付前删除。

**七、视图不写数字。** 两张脸的字号、间距全部读 `SessionActivityLockMetrics` / `SessionActivityIslandMetrics`；`SessionActivityFacesTests` 读 widget 与 RemoteKit 两份源码，断言每个 `.font(` 都是 `.system(size: Metrics.<名>)` 且没有数字字面量。

**八、claim 在四种 phase 都有话。** `SessionActivityState.claimLine`：wire 送来的行去掉首尾空白后为空，就按 phase 回退（`Running` / `Waiting for your answer` / `Stopped` / `Turn finished`）。空 `Text` 高度为零，那行会消失而上方的间距留着。两张脸共用同一个 claim 值（`SessionActivityClaim`）。

**九、头像骑在整列的中线上，块在 platter 里居中。** 对齐拆成两层：外层仍是 `HStack(alignment: .top)`，计时因此还在右上角；**头像与文字列**单独成为内层 `HStack(alignment: .center)`，头像的垂直中心落在 kicker + 名字 + claim（等待态还有 question/options）这一整列的**布局**中线上。整卡最后是 `.frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)`：platter 给的高度比内容多时，块落在它的中线上，上下空气相等；platter 按内容长高时这一层没有可分配的高度，等于空操作。这条不碰第三条的纪律——它只移动整块，不拉伸内容，也不和系统谈判任何一行的高度。

**十、卡面底色归系统，本轮不改代码。** 复核结论：`Remote/Widgets/*.swift` 与 `Remote/Sources/RemoteKit/*.swift` 里没有任何 `.background(`、没有 `containerBackground`、没有 `activityBackgroundTint`、没有材质（唯一一处 `containerBackground` 是 [WhaleRosterWidget.swift](../../../../ios/Widgets/WhaleRosterWidget.swift) 第 18 行主屏卡的）。SDK 取证（iPhoneOS27.0）：`activityBackgroundTint(_:)` 是 `extension SwiftUICore.View` 上的修饰符，声明在 `WidgetKit.framework/Modules/WidgetKit.swiftmodule/arm64e-apple-ios.swiftinterface:1336`（iOS 16.0+）；文档原文是「Sets the tint color for the background of a Live Activity that appears on the Lock Screen.」，参数说明是「The background tint color to apply. To use the system's default background material, pass `nil`.」（`arm64e-apple-ios.swiftdoc`，`strings -a` 第 1880-1889 行）。也就是说：**不设 tint 时默认就是系统的 background material**；设一个 Color 只是给这层材质上色，文档没有任何一处说 Color 的 alpha 会替换材质的透明度。唯一带「材质」语义的 `WidgetTexture.glass` 挂在 `WidgetConfiguration` 上，且标注 `@available(visionOS 26.0, *)` 与 `@available(iOS, unavailable)`（同一份 swiftinterface 第 1648-1654 行），锁屏实况卡用不上。结论：SDK 没有任何 API 能把锁屏实况卡的 platter 变成玻璃材质，**不猜、不改代码**；要玻璃只能是系统自己变。自己叠 `.ultraThinMaterial` 更不行：platter 是系统组件，叠上去在真机上就是双层磨砂，本地渲染证明不了真机效果。

## Alternatives considered

**继续用两个 `Spacer(minLength:)` 分配空气。** 落选：spacer 与 platter 争夺同一个高度，且会把"内容多高"变成一个运行时才能看见的结果；上一版真机就是这么变成"内容只有理想宽度、右侧 3/4 空"的。

**头像留在 28pt 的圆形 badge。** 落选：28pt 的圆在通知图标旁边读成一个 chip；通知图标是 38pt 圆角方，跟它并排的卡必须同尺度，否则整叠通知里这张卡是"另一个控件"。

**claim 留在 13pt。** 落选：通知的正文与标题同为 15，claim 正是这张卡的正文；13 会把它读成注释，而 claim 是"这一回合在做什么"的答案。claim 与 name 同档之后，卡仍是三档。

**岛展开态保留行距 1、padding 2。** 落选：harness 实测 35pt，超 32pt 预算；按 brief 的优先顺序先压行距（1 → 0）再把 padding 压到 1，实测 32.0，第二行保住。

**只把 badge 缩小、其余照旧。** 落选：真正的问题是宽度分配与高度协商，不是某个尺寸。

**claim 留在 header 行下面（第一版）。** 落选：那不是"在下面"，是"在另一条规则下面"——头像的高度参与了文字的行距，名字与 claim 之间空出 11.7pt；文字收进一列之后，每行左缘同线、行距只归 `bandSpacing` 一条规则。

**选项用 `·` 连成一行。** 落选：标点干结构的活（KFL L4），而且这个卡面里 `·` 已经表示"workspace · 名字"；两个 `Text` 之间的 10pt 间距本来就是"这是两件事"的读法。

**把 waiting 卡压进 100pt：删掉 question 行或 claims 之外的证据。** 落选：question 与 options 是"值不值得解锁"的那一句，不是可以为了高度丢掉的装饰；要压高度就合并 question 与 options 那一行（layout B，见下），而不是删掉信息。

**把 `SessionActivityLockBody` 留在 widget target，靠注释说"可以被 harness 托管"。** 落选：widget target 只能在 iOS 编译，Mac 上根本渲染不了；一条与现状不符的注释比没有注释更糟。

**把渲染器塞进仓内（新 target / 新 scheme）。** 落选：它是一次复核工具，不是产品的一部分；放进仓里就要跟着 `Package.swift` 与工程维护，还会把"卡面长什么样"变成 CI 资产。

**删掉岛的 claim 行以换高度。** 落选：那一行是这条岛存在的理由；压行距与 padding 之后它放得下。

**把整张卡的 `HStack` 直接改成 `alignment: .center`。** 落选：头像与文字列确实居中了，但计时也跟着掉到卡片中段——右上角的时间是这个卡面照通知排版的一部分，这一轮没人要求动它。居中对齐只加在头像与文字列这一对上。

**用 `.activityBackgroundTint(Color.white.opacity(0.4))` 冒充毛玻璃。** 落选：SDK 只说它给背景**上色**，并明说 `nil` 才是「系统的 background material」；没有任何依据说半透明 Color 会把这层材质变得半透明。在真机上它是给系统材质蒙一层白纱，既不是玻璃，也不再是原来的白，还多一个没人要的颜色。

## Consequences

- **头像的垂直位置是量出来的，不是看出来的。** 仓外 harness（360pt 宽、3x、按实测高度渲）报墨迹包围盒：fresh 卡 81pt，头像 21.7-59.7（中心 40.5），文字列墨迹 14.3-68.0（中心 41.0），差 **0.5pt**；waiting 卡 119pt，头像 40.7-78.7（中心 59.5），文字列墨迹 14.3-106.3（中心 60.2），差 **0.7pt**。这零点几是「文字墨迹」与「文字布局盒」的差（行上缘留着 ascent），不是对齐误差；布局上两者共用同一条中线。
- **头像按整列居中，因此在 waiting 的长列里它落在中段。** 这是取舍本身，不是副作用：waiting 的文字列有五段（kicker / 名字 / claim / question / options），头像跟着整列走，于是它不在第一行旁边，而在这一列的中段。真机反馈要的就是这个位置；若以后觉得长列里它太低，能改的只有「按哪一列居中」，不是「居中还是不居中」。
- platter 比内容高时块居中：同一张卡把画布从 81pt 拉到 121pt（waiting 119 → 159），墨迹上缘 14.3 → 34.3、下缘 68.0 → 88.0，上下空气 34.3 / 33.3——差 1pt 是墨迹包围盒取整。harness 画布不是 platter，真机给多少高度仍属未证明。
- **复核卡面底色（本轮）。** 命令：`for pat in '\.background\(' containerBackground activityBackgroundTint ultraThinMaterial Material; do grep -rnE "$pat" Remote/Widgets/*.swift Remote/Sources/RemoteKit/*.swift; done`；结果：五组 pattern 只命中 `Remote/Widgets/WhaleRosterWidget.swift:18: .containerBackground(.fill.tertiary, for: .widget)`（主屏卡）。锁屏实况卡的白色底是系统的 platter，仓库里没有一行画它。
- 锁屏卡内容实测高（文字收进一列后）：fresh / stale **81pt**，waiting **119pt**（platter 按内容长高）。验收给的 62/80 画布是从旧卡估的，不是测量值：按 62/80 渲染会把 12pt 空气压到 0、waiting 的 options 行被裁。同一 harness 另出三张按实测高度渲染的图，作为卡面真实形态的证据。
- **waiting 的两种排法都出了图，代码里只有 A。** A（现状）：question 与 options 两行，119pt。B（对照 mock，只在仓外 harness 里）：question 与 options 合成一行 13pt，**101pt**。B 的代价是 question 与选项读成同一行标签，收益是降 18pt；等真机复核后由人拍板，选定之前不进仓库。
- 长名字（20 个字形簇，例如"把发布分支上的 flaky 测试彻底修掉再打标签"）：锁屏 fresh 仍是 81pt，名字被布局二次截断到列宽，**计时仍在右缘**（墨迹右缘 354.7/360）；岛 130x34 里名字截到"把发布分支上的…"、claim 仍在、块高仍是 32.0pt。
- 岛两行块实测 32.0pt（130 与 160 两个宽度相同），在 34pt bay 里完整可见；claim 行在，且是 11pt secondary。
- 岛展开态不再画提问块与 "N more running"（两行放不下）。它们仍在锁屏卡上。
- 岛展开态 stale 时 trailing 为空，"As of …" 只出现一次。
- `SessionActivityDisplayName.limit = 20` 是设计预算：锁屏 15pt 与岛 13pt 两处共用同一个上限，真机若仍被布局二次截断，先调这一个数。
- `SessionActivityAttributes.title` 已删除（无调用点）；锁屏卡与 VoiceOver 都走 `displayTitle`，岛的第一行只走 `displayName`。
- 仍属未证明（只有真机截图能拍板）：leading bay 真实可用高度是否 ≥32pt；右侧锚定后计时是否真的贴到灵动岛右缘（系统 bay 的内边距没有测量）；platter 是否接受 81/119 的内容高度而不裁；"计时文本贪心"这个根因判断来自回归形态与布局规则，尚未在真机上做单点复现；38pt 圆角方头像在 3x 屏上是否仍然清晰（资源是 480px 的方裁，38pt 对应 114px）。另有本轮新增的一条：真机 platter 是否给比内容更大的高度——卡根上的 `maxHeight: .infinity` 只有在那种情况下才看得出来，内容高度下它是空操作。

## 已知限制 / 后续

**`WidgetCopy` 的 locale 泄漏只修了实况卡的两张脸。** `Text(_:format:)` 画日期时会用视图环境的 locale 覆盖 format style 上钉的 locale，所以只要日期是以"Date + format style"交给 `Text`，就必须在**被渲染的 face 根上**补 `.environment(\.locale, WidgetCopy.locale)`（不能改成先 `formatted()` 再画字符串：那会失去系统随时钟重画的能力）。

- 本轮已修：[SessionActivityFaceViews.swift](../../../../ios/Sources/RemoteKit/SessionActivityFaceViews.swift)（锁屏卡 + 岛的两行）。
- 仍可能有同一泄漏、本轮按边界**没有动**：[WhaleCopy.swift](../../../../ios/Widgets/WhaleCopy.swift)（三个 `Text(date, format:)` 的组装点）、[WhaleLockWidget.swift](../../../../ios/Widgets/WhaleLockWidget.swift)（`stamp` / `asOf` / `inline` 三处）、[WhaleRosterWidget.swift](../../../../ios/Widgets/WhaleRosterWidget.swift)（`asOf` 一处）、[SessionActivityWidget.swift](../../../../ios/Widgets/SessionActivityWidget.swift) 的紧凑态 trailing（`WhaleCopy.stamp`）。
- 复核方法：中文系统上渲染这些 face，日期应当仍是英文；仓外 `ImageRenderer` harness 就能直接看到（stale 卡最初印出 "As of 3 分钟前" 就是这么发现的）。
