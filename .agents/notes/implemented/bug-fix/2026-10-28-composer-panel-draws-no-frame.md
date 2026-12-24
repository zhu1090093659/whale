# Agent Note: 输入条面板不再自绘外框，上下留白收成圆角差

Status: implemented

## Problem

2026-10-28 用户拿真机截图报了一处观感问题：会话页「顶部和底部不太协调，border 有点多余，配合 border 那圈 padding 顶和底的显得过大了」。

量出来的现状是两层边夹着一圈 padding：

- 面板外圈：[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的 `.dsGlass(.composer, cornerRadius: DS.Radius.panel)`，而 `DSGlassRole.composer.wearsHairline` 为 true，于是 `DSGlassSurface` 在玻璃面上叠了一条 1pt 的 `DSColor.glassStroke`——3x 截图上左缘是 5px、RGB 202,201,209。
- 输入框自己一层：同一文件的 `.dsContentSurface(DS.Radius.field)`，surface1 白底 + 1pt `DSColor.separator`，左缘落在 x=84..86px（28pt）。
- 两线之间只剩面板的 `.padding(DS.Space.m)`，四周 12pt。外框加内框加 12pt 环，"框套框"读起来比它实际占的还重。

同一处还埋着一句自相矛盾的话：`DS.Radius.field` 的注释写 "the panel's radius minus the panel's own inset"（20 − inset = 12 ⇒ inset 应为 8），代码给的却是 12。

## Decision

1. 面板不再自绘外框：composer 的 `wearsHairline` 改为 false，`DSGlassSurface` 因此不再叠 `glassStroke`。面板与页面的分界改由输入框和 chips 的实体面承担——它们本来就是控制层里唯一需要底面的东西。
2. 面板上下内边距 12 → 8（`DS.Space.s`），左右保持 12。左右是**对齐伙伴**：字段左缘 28pt 与转录卡片文字同在一条线上，收掉它会把三块控制层一起推离正文。上下 8 正好是 `DS.Radius.panel`(20) − `DS.Radius.field`(12)，字段圆角因此贴着面板圆角内嵌，而不是漂在一条更厚的环里。
3. `SessionDetailView.composer` 的文档注释同期改写：横向内缩那条规则与纵向内缩这条规则分开写，不再共用一句 "its inner inset is `DS.Space.m`"。

chips 的实体面（`ChipButton` 的 `dsContentSurface`）没有动：那是每个控件自己的面，不是面板的框。

2026-10-29：chips 与草稿字段的实体面后来都收掉了，这一摞只剩面板一层形，理由与代价见 [输入框这一行只剩一个字形档和一层框](../simplification/2026-10-29-composer-row-one-glyph-size-one-box.md)。

同日再往前走一步：上下内边距 8 → 4（`DS.Space.xs`），字段与控件行之间 8 → 4。
同日再一笔：面板与它下面那行读数之间的间距 8 → 4（`DS.Space.xs`），且读数在它那 44pt 触摸目标里改为顶对齐。

再一笔：滚动控制那一行（`Earlier messages` / `/` / 跳转）从页面 VStack 的末尾搬进 composer 自己的栈——它画在外层时，与面板之间隔着转录取景的尾部内距，读起来像"这一行浮在半空"；搬进来之后它与面板共用同一个间距（4），弹层仍从这一行的上沿向上展开（F25 的结论不变）。同日把 `Code` 卡片的字形从 `.terminal` 换成 `.code`：原先它与卡内 `Run command` 那一行同形，一块卡片和它里面的一次终端执行读成了同一个记号。


同日再一笔（同日）：那条 `.ignoresSafeArea(.container, edges: .bottom)` 从 **composer 移到整页**上。留在 composer 上时，它把这一块画出自己的布局槽 34pt 之外，而转录的槽位没动——差额就站在两者之间。实测：卡片底边到"滚动键那一行"的间隙 **38pt → 8.7pt**（剩下的 4pt 是转录取景的尾部 token，其余是那一行自己 44pt 触摸带里文字上方的余量）。

同一天还去掉了转录的一个手算地板：`minHeight: viewportHeight - headerHeight` 把两个测量相乘成"关于视口的第二个真相"，任一滞后都会让盒子比页面高，差额落到最后一行下面。现在只有空转录要地板（它居中），非空交给 `.defaultScrollAnchor(.bottom)`。

再一笔（同日）：整个输入区不再停在安全区上沿——`.ignoresSafeArea(.container, edges: .bottom)` + 下内边距 16，控件与读数因此落到离**物理底边** 16pt 处（实测截图：读数文字底 15.7pt）。底部那 34pt 的 Home 指示区此前被当成留白用掉了，这是"离屏幕底太远"的主要来源。键盘升起时走的是另一套 inset，不受这条影响；16pt 保证文字仍高于指示条本身。原因是这一行本身就是"一个行高的文字包在一个触摸目标里"——44 里约 12 是文字上方的空气，再叠一个 8 的栈间距，读起来就是面板底下空了一大块。数字与字形都没动。第 2 条那个"20 − 12 = 8 的同心"算式到这里失效了——它服务的字段圆角已经被收掉，算式没有对象。同一轮还把"读数"那一行（`UsageLine` 与未配对提示）搬出面板：一块面板里同时装"写东西的地方"与"这台机器此刻的读数"，为了同时装下两者才留出那些高度。左缘缩进仍是 12，未动。

## Evidence

真机 iPhone 17（`00008150-001C225C3EBB401C`）Debug 装机，`--payload-url whale://session/<id>` 直达该会话后截图：

- 面板左缘那条 5px 灰线消失；剩下的 2px 淡紫是 Liquid Glass 自身渲染的边缘高光（系统材质，不是本仓描边）。
- 上下环 36px → 24px（3x 像素），左右仍是 36px。
- 未证明：深色外观、Duo 折叠形态、UI 测试套件（这一轮只跑了设备版构建与真机截图）。

## Alternatives considered

- **保留面板外框、去掉输入框的白底与描边**：面板成为唯一的形，但输入区失去自己的底面，光标与文字落在玻璃面上不再分面。
- **两层边都去掉**：最干净，可面板底色只是 canvas 55% 的洗色，去掉两边后输入条几乎与页面同色，边界只剩留白。
- **上下左右一律收到 8**：圆角上更"同心"，但字段左缘会退到 24pt，偏离转录卡片文字的 28pt，与「控制层与正文同一条线」那条规则冲突。
- **顺手删掉 `wearsHairline` 与 `glassStroke`**：改动后全仓只剩这一处读者、且恒为 false，是可回收的死分支；但删令牌会牵动 `docs/ui-liquid-glass.md` 冻结契约里的令牌表，不属于这次观感修复的范围，留作后续简化。
