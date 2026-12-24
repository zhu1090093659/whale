# Agent Note: 提问卡一次一题，单题可滚并带渐隐；两个头部圆统一 44pt

Status: implemented

## Problem

真机上宿主一次问了五个问题（每题带推荐理由、多选、带描述的选项），[QuestionCard](../../../../ios/App/QuestionCardView.swift) 被放在会话页 `VStack` 里、transcript 与输入条之间，用的是"要多少给多少"的高度。后果是三个：transcript 被挤成零高、输入条被顶出屏幕（而输入条正是答题要用的东西）、卡片超出屏幕的那截**没有任何容器可以滚到**。用户原话："直接把几个问题全都铺满了，还不能上下滑动"。

同一轮里还有第二件事：页面右上两个圆——导航栏的 link mark 与名册 chrome 行的筛选胶囊——右缘已对齐，但**大小不统一**：系统玻璃胶囊把 link mark 撑到 53.3pt，筛选胶囊 44pt。

先落地的第一版是"一页多题 + 上限 + 中间带滚动"。这一版在真机上用五个问题的夹具跑过一轮，用户据此给出三条判断：**改成一页一题**、**可滚处要渐隐**、其余（上限 50%、图标蓝 #3272AE、深色品牌 #9AC0E9）维持。本文记录的是这轮之后的最终形态。

## Decision

### 1. 一次一题

- 卡片带一个 `step`，标题下多一行 `Question 2 of 5`：一页一题时，"还剩几题"是人唯一需要而原设计给不出的信息。
- 单选项被点中后 **260ms 自动翻页**（勾选先落地），连续两次快速点击只翻一页（用调度时的 `step` 做守卫）。单选自动翻页是因为：勾上了还要再点一次"下一页"的是表单，不是提问。
- 多选与手输不自动翻：它们没有"选完"这个瞬间，用 **Next** 前进。
- 最后一页才是 **Answer**（或 `Send answer`）；`everyQuestionAnswered` 的门禁没变，所以即使中间漏答，提交按钮仍然是灰的。
- 第二页起出现 **Back**：自动翻页翻过头必须能退回来，而不是重开卡片。

### 2. 卡片浮在页面上，不再占一列

原实现把卡片放进会话页的 `VStack`（transcript 与输入条之间），于是它一到就挤走上方的 transcript，长起来又把输入条往下推——用户原话："把绘画界面的组件卡片直接给顶上去了……应该做成类似 pop 的效果"。

- 卡片挂在 **transcript 的下缘**（`transcript.overlay(alignment: .bottom)`）：那条边就是输入条的上缘，所以既不用测输入条高度，也不会碰到输入条的布局。
- 第一版挂在页面下缘、给输入条实测高度留 padding，并用 `.contentMargins(.bottom,…)` 给 transcript 预留卡片高度。**这是错的**：contentMargins 会让 tail 判定（`contentSize - containerSize - offset <= tailReach`）永远差一截，"回到最新"按钮因此时灵时不灵。改成挂在 transcript 上之后，滚动几何一个字没动，卡片出现不再影响任何滚动判定。
- 上限与一页一题保持不变；卡片层高度随输入条高度（键盘）与题目数量变化。

### 3. 单题可滚、有上限、底部渐隐

- 上限仍由页面给：`页面高 × 50% ÷ 同时打开的卡片数`（[SessionDetailView](../../../../ios/App/SessionDetailView.swift)）。一页一题之后这个上限很少触发，它现在的角色是"选项集合本身比卡片还高"时的保险。
- 卡片在 `ScrollView` 里量当前题的真实高度，`frame(height:)` 取 `min(内容, 上限)`；测量在 `step` 变化时清零，避免上一题的高度带到下一题。
- 渐隐：内容超上限且尚未滚到底时，在中间带底部叠一条 24pt、`surface1` 从 0 到 92% 的渐变。裁切只说"被截断"，渐隐才说"还能往下"。滚到底（`onScrollGeometryChange` 判定，2pt 容差）渐隐退场。
- 短卡片不做橡皮筋（`.scrollBounceBehavior(.basedOnSize)`）——它不是滚动面，只是一张碰巧能滚的卡片。

### 4. link mark 自绘 44pt 圆，与筛选胶囊同尺寸

- 导航栏给 trailing 项套的共享玻璃胶囊由系统定尺寸（实测 53.3pt），拿不到 44。`.sharedBackgroundVisibility(.hidden)` 摘掉它，圆由控件自己画：`Circle()` 填 `surface1` + `glassStroke` 发丝线，边长 `DS.Metric.tapTarget`（44）。
- 实测（3x，屏宽 1206px）：

| | 直径 | 右缘距屏右 |
|---|---|---|
| link mark | **132px = 44.0pt** | **16.0pt** |
| 筛选胶囊 | 131px = 43.7pt | 16.0pt |

同一个轨道、同一个尺寸，差 1px 是抗锯齿。

### 5. 夹具

`-WhaleQuestionLong 1`（[Automation.swift](../../../../ios/App/Automation.swift)）现在种五道题：长题干、推荐理由、带描述的选项，其中一题是多选——就是真机上溢出的那个形状。`-WhaleQuestion`（单问题）保持原样，因为 ComposerUITests (`Remote/UITests/ComposerUITests.swift`, retired) 断言的是那张卡。

## Alternatives considered

- **一页多题、中间带滚动**（本文件上一版的做法）：能滚，但五段挤在一个滚动面里，"还要答几个"不可见。真机跑过一轮后用户改为一页一题。
- **每题一屏但只在最后显示进度**：省一行，但答题时看不到自己走到哪了。
- **用系统滚动条代替渐隐**：也表达"还能往下"，但只在滑动时出现，静止时等于没有提示。用户选了渐隐。
- **把卡片挪进 transcript 的滚动容器**：会改变 tail-pin（跟随末尾）语义，卡片会被一起滚走——而它是当前正在回答的东西。
- **弹成 sheet**：最省布局，但把"回答"从它所在的对话里搬走，答题时看不到上下文。
- **给卡片一个固定高度**：短问题变成半屏空盒子。
- **把筛选胶囊放大到 53pt 去凑系统胶囊**：方向反了——44pt 是平台控件尺寸，系统胶囊的 padding 不是我们的接口。

## Consequences

- 自动翻页可能翻过头：Back 是第一页以外每一页的固定出口。手输内容不受自动翻页影响（它不触发翻页）。
- 卡片高度随当前题变化；键盘弹出会改页面高度，从而重算上限，长题会重新进入滚动状态。
- 一页一题让原来的"上限 + 滚动"退居保险位置：真正的常态是"一题刚好装下"。若以后有人把多个问题塞回一页，这套上限仍然接得住。
- link mark 的圆现在由我们画：改玻璃/描边口径时要和筛选胶囊一起看，否则会再次一大一小。
- `-WhaleQuestionLong` 只在 DEBUG 构建里。

## Evidence

- 浮起的卡片：渲染（`docs/evidence/2026-10-18/ui-2026-10-18-question-card-floating.png`）——卡片悬在输入条之上、转录区没有被压缩，输入条仍在原位。
- 五问第一页：渲染（`docs/evidence/2026-10-18/ui-2026-10-18-question-card-1of5.png`）——`Question 1 of 5`、单题、Next 置灰、输入条在屏内。
- 单问：渲染（`docs/evidence/2026-10-18/ui-2026-10-18-question-card-1of1.png`）——`Question 1 of 1`，底部是 Answer。
- 溢出时的渐隐：渲染（`docs/evidence/2026-10-18/ui-2026-10-18-question-card-fade.png`）——辅助功能字号（`accessibility-extra-extra-large`）下内容超过上限，"The old film's" 在下缘淡出，Next 仍固定在卡片底部。
- 真机：同样五问的卡在 iPhone 17 上渲染正常（`Question 1 of 5` + Next），用户随后在真机上把五个问题答完并提交。
- 边界：滚动与点按手势没有由命令行驱动过（仓库口径见 [Remote/README.md](../../../../ios/README.md)），上面的可滚证据是结构与渐隐渲染；交互本身由用户在真机上验证。
