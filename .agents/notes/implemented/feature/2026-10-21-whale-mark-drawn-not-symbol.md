# Agent Note: 品牌符号从 water.waves 换成自绘的鲸鱼剪影

Status: implemented

## Problem

三处 Widget 表面把 SF Symbol `water.waves` 当品牌符号：实况卡的四个岛呈现
（[SessionActivityWidget.swift](../../../../ios/Widgets/SessionActivityWidget.swift)）、
锁屏圆形配件的空态（[WhaleLockWidget.swift](../../../../ios/Widgets/WhaleLockWidget.swift)）、
控制中心的开启单元（[WhaleOpenControl.swift](../../../../ios/Widgets/WhaleOpenControl.swift)）。
真机（iPhone 17，1206x2622，3x）在岛的紧凑前槽里按 17pt 画出来，读到的是一道或三道波纹：
它说的是"水"，而说"水"的 App 不止一个，它没有说是谁。

品牌是鲸鱼——App 图标 `Remote/App/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png` 是一只
蓝发鲸鱼女仆，围裙上还有一只小鲸鱼。符号和品牌对不上，是这次要修的东西。

SF Symbols 里没有鲸鱼。`fish` / `fish.fill` 是最接近的海生动物，但它是鱼；把 `water.waves`
换成语义更近的符号这条路走不通，所以符号要自己画。

第二个问题是一处定义三处共用。三处原来各写各的字符串，改一次要改三个地方，而且没有一处能被
`swift test` 碰到：Widget extension 在 Mac 上跑不了测试，本仓又没有模拟器。

## Decision

**四件事。**

1. **用纯 SwiftUI 的 `Shape` 画，不用图片资源。**
   `Remote/Sources/RemoteKit/WhaleMark.swift` 里是 `WhaleMarkGeometry`（一个闭合身体环、一个
   闭合尾鳍环、一颗可选的眼睛，全是归一化到 1x1 单位框的贝塞尔段）、`WhaleMarkShape`（把几何
   变成 `Path`）和 `WhaleMark`（按一个字形框的边长画出来的 `View`）。**不是图片**的三个理由：
   - **颜色跟环境走。** 填充用 `.foreground`，于是 `foregroundStyle` 说什么它就是什么——锁屏
     在深色表盘上是亮白、浅色表盘上是深色、控制中心是它自己的渲染模式。一份图形覆盖所有极性，
     不需要第二张资源，也不需要为每个渲染模式出一个色。
   - **没有资源可加。** 本仓的硬约束是不加图片资源；而且一个 13pt 的 PNG 在 3x 屏上要么被缩放
     糊掉，要么得为每个尺寸各出一张。
   - **可被 `swift test` 断言。** 形状是数据：环闭合、采样点全在 0..1 内、墨迹横向铺满框、眼睛
     只在 16pt 及以上出现、眼睛的环绕向与身体相反（这是非零填充打洞的方式）。这些断言在
     `Remote/Tests/RemoteKitTests/WhaleMarkTests.swift`，是这次唯一能在 Mac 上跑的验收。

2. **形状放 RemoteKit，不放 Widgets。** 三个 Widget 文件本来就 `import RemoteKit`
   （`WidgetRoster`、`WidgetCopy` 都在那里），放进去就是一处定义三处共用。代价写在明处：
   RemoteKit 从"纯协议与状态内核"第一次引进了 SwiftUI（`import SwiftUI`），因为它现在同时是
   Widget 的展示素材库；一个 `Shape` 是几何不是逻辑，内核的传输侧一个字没动。

3. **三处替换点。**
   - `SessionActivityWidget`：删掉 `SessionActivityMark`（那个 `water.waves` 常量）和
     `SessionActivityGlyph` 这层包装，四处直接写 `WhaleMark(points:)`——展开态前区 17pt、
     最小态 14pt、紧凑前槽 17pt、锁屏卡 16pt。字号没变，方框没变（`WhaleMark` 仍占一个
     `points` 见方的字形框），变的只是框里画什么，所以岛的槽宽和行布局都不用重算。
   - `WhaleLockWidget`：圆形配件的空态里，首启那一面画 `WhaleMark(points: 13)`；故障那一面
     保留系统自己的 `exclamationmark.triangle`——"这个文件读不出来"是关于 App 的事实，不是品牌
     的一部分，两个空态也必须长得不一样。
   - `WhaleOpenControl`：`Label("Open", systemImage: "water.waves")` 改成
     `Label { Text("Open") } icon: { WhaleMark(points: 16) }`。

4. **无障碍不动。** 图形继续 `accessibilityHidden(true)`，而且这条从调用点移进了 `WhaleMark`
   自己，漏写的调用点也不会把它读出来；三处原有的整句标签（`SessionActivitySpeech`、
   `WidgetCopy.spoken`、控制单元的 `Label` 标题）一个字没改。

## 13pt 的取舍

尺寸是四个：13（锁屏圆形空态）、14（最小态）、16（锁屏卡）、17（岛的前区和紧凑前槽）。13pt
在 3x 屏上是 39px 宽、约 16px 高的墨迹，能装下的细节非常少。取舍有三条：

- **眼睛从 16pt 起才画。** 13pt 下眼睛只有约 1pt，正落在头部最厚的地方，抗锯齿会把它抹成一个
  污点而不是一只眼。16pt 及以上才画（`WhaleMarkGeometry.eyeMinimumPoints`），这条既在渲染里
  生效，也是测试断言的边界（13/14/15.99 不画，16/17 画）。
- **尾鳍的两瓣必须胖。** 细长分叉是"鱼尾巴"的图形词汇，而且 13pt 下细瓣会在两侧抗锯齿之间碎成
  灰雾；瓣宽约 2pt 才留得住实心核。所以尾鳍是一个胖 V、缺口很浅（缺口顶点只比瓣尖往左约 0.08
  单位），13pt 下它读起来是一整片尾巴，17pt 下才看出是两瓣。
- **比例先于细节。** 13pt 能表达的是轮廓，不是特征：身体长而低（宽高比 2.4:1）、头钝而大、尾鳍
  抬起越过背线。鱼的身形是高的、尾巴长在身体中线上，这三条正好把两者分开——这是 13pt 下唯一
  还活得下来的区分手段。

## 真机两轮

两轮都走 `xcodebuild -destination 'platform=iOS,id=00008150-...'` + `devicectl install/launch`
+ 截屏，每轮看完截图再改：

- **第一轮**：紧凑前槽 17pt 处，鲸鱼立住，但眼睛离头部前缘只剩约 1.8px（3x），前脸看起来像被
  戳了个洞。
- **第二轮**：眼睛中心从 0.073 移到 0.098（单位框内），半径 0.0378 → 0.0355，前缘留出约 3.2px
  的墨迹边；同一处 17pt 的眼睛这才读成眼睛。测试仍过（眼睛完整落在头部内、离轮廓的最近距离
  大于半径、绕向相反）。

放大看两轮都是"一头钝、一根胖尾鳍、一颗眼"的单色剪影，17pt 能认出是鲸，13/14pt 是同一头鲸少
了眼睛。判断用的原始截图不在仓里（证据留在 `/tmp`，与本目录的规则一致——这里只写为什么）。

## Alternatives considered

**继续用 `water.waves`，只是画大一点。** 落选：真机上它 17pt 已经只被读成波纹；放大只是把
"波纹"放大，信息量仍然是零，而且它和品牌没有任何关系。

**换成 `fish.fill`。** 落选：它是鱼（还带鱼鳍），不是鲸；把品牌画成别人的动物，比画得不像更糟。
它在控制中心仍作为一行兜底留着（见"未证明"）。

**加一张 PDF/SVG 矢量资源进 `.xcassets`。** 落选：本仓的硬约束是不加图片资源；而且矢量资源的
颜色由渲染模式决定，不像形状那样直接吃 `foregroundStyle`，锁屏深浅两种表盘要多一份配置。

**用 `Canvas` 画。** 落选：`Canvas` 适合逐帧或大量图元，这里是四条静态曲线；它还会让填充规则
（非零 vs 奇偶）变成需要自己实现的东西，而 `Shape` 配 `fill()` 已经给对了。

**把形状写在 Widgets 里（例如 Widgets 目录下一个 `WhaleMark.swift`），让三个文件共用。**
落选：Widget extension 在 Mac 上跑不了 `swift test`，形状写在那里就只剩"看一眼"这一种验收；
放进 RemoteKit 才有上面那组断言可用。

**身体和尾鳍分开填充（两次 `fill`）。** 落选：两处填充在腰部的接缝会露出一道亮边，而且多一层
合成。现在是一个 `Path` 里两个环、非零填充（重叠处按并集算），眼睛是第三个环、反向绕，所以
"打洞"不需要遮罩或混合模式。

**给鲸鱼加喷水、加嘴线、加胸鳍。** 落选：三者都要在 13pt 下活下来，而 13pt 的 39px 里能留给它
们的是 1-2px，结果是三个污点。鲸鱼这个品牌符号在 13pt 只保轮廓。

## Consequences

- 一处定义、三处共用：三处都写 `WhaleMark(points:)`，改形状只改 `WhaleMark.swift` 一处，而且
  改完 `swift test` 会先说话。
- RemoteKit 现在 `import SwiftUI`。这是本包第一次依赖 UI 框架，`Remote/Package.swift` 的平台
  声明（iOS 26 / macOS 15）足够，测试仍在 Mac 上跑；但它意味着 RemoteKit 从此不能说"与 UI 无关"，
  只能说"与传输无关"（那条没变：它仍然不链任何 Tailscale/传输框架）。
- 方框尺寸没变、墨迹变矮：鲸鱼在 16/17pt 的方框里只占约 41.2% 的高度，比原来那个按 17pt 字号
  画的符号矮。真机紧凑前槽里观感是"一枚横向的品牌标记 + 名字"，不是"一个图标 + 名字"；如果以后
  要让它更有分量，先动 `points` 再动几何。
- 眼睛的分界在 16pt，所以四个尺寸里 13pt 和 14pt 是"无眼鲸"，16pt 和 17pt 是"有眼鲸"。这是有意
  的降级，不是漏画。
- 实况卡那三处（岛紧凑前槽 17pt、岛展开前区 17pt、锁屏卡 16pt）随后换成了角色脸部圆裁头像，
  见 [whale-badge-face-on-the-live-card](2026-10-21-whale-badge-face-on-the-live-card.md)；最小岛
  14pt 与锁屏圆形配件 13pt 仍是本文的剪影，本文其余决定（一处定义多处共用、眼睛从 16pt 起、
  颜色跟 foregroundStyle）继续成立。

## 未证明

- **控制中心的单元**没有在真机上看到：把一个单元放进控制中心是人自己的一次点按，本轮做不到。
  `ControlWidgetButton` 的 `Label` 里放自绘视图能否正常渲染、还是被退化成只有标题，没有证据。
  一行兜底是 `Label("Open", systemImage: "fish")`（系统符号里最接近的海生动物），但那是"能认"
  而不是"对"。这条同样写进了 `WhaleOpenControl.swift` 的注释。
- **锁屏圆形配件 13pt 的空态**没有在真机上看到：把配件加到锁屏同样是人工操作。
- **岛的展开态、最小态**（17pt / 14pt）和**锁屏卡 16pt** 没有出现在这两次截图里：截图当时岛上
  只有紧凑态。这三个尺寸的证据只有 `ImageRenderer` 的离屏渲染（13/14/16/17 × 深浅两种极性 ×
  3x/24x），那是同一份 Swift 代码画的，但不是真机。
- **浅色锁屏表盘上的极性**没有实测：形状吃 `foregroundStyle`，按构造会跟随，但没有一张浅底真机
  截图。
- 真机只验证了 iPhone 17（402pt 宽）。更窄的屏做不出证据（模拟器已删），本任务也没有动岛槽宽与
  行布局，所以按"未验证"记，不说安全。
