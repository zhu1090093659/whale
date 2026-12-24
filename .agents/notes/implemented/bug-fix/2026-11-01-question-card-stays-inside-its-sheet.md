# Agent Note: 提问卡停在自己的 sheet 里

Status: implemented

## Problem

2026-11-01 真机（iPhone 17，402 pt，HEAD `8ab4e9d`）上一条真实提问把卡画成了两头都被裁掉的一页：
`Waiting on you`、`Question 1 of 1` 和关闭叉被画在 sheet 上缘之外，`Skip` / `Answer` 被推到屏幕下缘之外，
中间只剩正文——而那两个按钮正是这道题的答案。用户原话：「APP提问卡目前有严重的视觉外溢问题」。

根因是上一轮的口径（[等你的卡从底部升起](../feature/2026-11-01-waiting-cards-rise-from-the-bottom.md)）把 detent 当成了上限：
「No ceiling handed to the card: the sheet's detent is the ceiling now」。**detent 是高度，不是约束**——
sheet 拿无界高度去排版自己的内容、量出自身尺寸、然后在自己那条边裁掉多出来的部分。卡片的正文带
`[QuestionCard](../../../../ios/App/QuestionCardView.swift)` 那时用 `frame(height: 内容自然高)` 定尺，
所以卡片永远等于自然高，超出的那一截既不在 sheet 里，也没有任何一个滚动面能滚到。

## Decision

**上限由申请 detent 的那一方算，卡只负责在自己的固定行之外把它用掉。**

- 页面（[SessionDetailView](../../../../ios/App/SessionDetailView.swift)）拿它自己申请的深度算上限：
  `pageHeight * 0.5 - questionSheetAir - (多卡时的栈行)`，`questionSheetAir` 就是
  `DS.Space.xxl + DS.Space.l`（48）——卡自己的上内边距与主页指示条那条 sheet 不给内容的带。审批卡当初用的
  也是这同一个数、这两条边，`a486423` 起不再用：那张 sheet 的头从 `DSSheetScaffold` 的大标题换成了自己的一行，
  detent 改成 `approvalHead`（64）+ `approvalSheetAir`（24），两个数各有各的量法，见
  [审批 sheet 只留一行头](2026-11-01-approval-sheet-heads-one-row.md)。
- 卡片把上限换算成正文带的高度：先量自己的三段固定行（标题、页码、页脚）与 VStack 的三处间距、两处内边距，
  再用「上限 − 这些」封住 `ScrollView`。固定行是**量**出来的而不是数出来的：页脚在
  `request.isContinued` 时会多折一行，标题也随动态字号变高。
- 一句话：`maxHeight` 的语义从「正文带的上限」改成「整张卡的上限」，文档注释同一次改掉。

真机实测（同一条长问题，HEAD + 本改动）：`上限 314 pt / 正文自然高 361→384 pt / 固定行 161.33 pt /
正文带 152.67 pt`，卡片落在 sheet 内，标题、页码、关闭叉、`Skip`、`Answer` 全在屏内，正文带照旧渐隐可滚。

## Alternatives considered

- **在 sheet 里量出房间**（把一个 `frame(maxHeight: .infinity)` 的槽挂在卡上，`onGeometryChange` 读它的高度）：
  本轮先写了这一版，真机上被证明是错的——sheet 的内容按无界高度排版，那个「撑满」的槽量到的是卡自己的高
  （实测 `room = 522.33 = 161.33 + 361`），夹取退化成不动点，等于没夹。落选，证据留在上面这组数里。
- **把 detent 当上限**（上一轮的做法）：落选原因即 Problem——detent 只裁不夹。
- **`.presentationSizing(.fitted)` 让 sheet 长到卡的高度**：一行长选项集就能把 sheet 顶出屏幕，等于把外溢
  从卡片搬到窗口。
- **detent 提到 `.large`**：一道题占满整屏，转录与输入条一并让位，与「半屏、正文留一半」这条既有判断冲突。
- **给卡加 `.clipped()`**：裁掉的正好是页脚，把「看不见」换成「够不着」，不是修。
- **整张卡放进一个 ScrollView**（审批卡就是这个形状）：标题、页码与两枚答案控件会跟着滚走，答题时不知道自己
  在答第几题、也够不到提交。
- **把上限写成常量**：设备与动态字号都会变，等于用一个新的魔数替掉旧的。

## Consequences

- 长问题下卡片总是填满上限（正文带被夹到剩下的全部高度），短问题仍是短卡——夹取的上界是上限，不是「撑满」。
- `questionSheetAir` 是一个必须跟着 sheet 语法走的数：将来给这张 sheet 加标题栏或不给主页指示条留白，
  这个数要同一次改。
- 页面第一帧 `pageHeight` 还是 0，上限为 nil：那一帧按自然高排，sheet 此时还在进场动画里，看不见。
- 极短屏（如横屏大字号）下若固定行本身就超过上限，正文带被夹到 0 而卡片仍高于 sheet——这是「这个 sheet 装不下
  这一道题」的退化情形，本轮没有为它造第二套形态。
- **未证明**：多卡（栈行 + 卡）那一支只在算术上成立，没有单独截图；375 pt 一类窄屏无证据（本会话只有 402 pt 的
  iPhone 17 与 Duo 模拟器）；横屏未验。
