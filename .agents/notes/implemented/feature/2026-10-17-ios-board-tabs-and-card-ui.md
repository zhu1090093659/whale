# Agent Note: iOS 看板 Tab 与卡片 UI

Status: implemented

## Problem

看板协议（[protocol-v1 §12](../../../../docs/protocol-v1.md)）与 `BoardStore` 已经落地，
但手机上没有任何入口：`BoardStore` 从未被构造，`SessionStore.attachBoard` 从未被调用，
所以 `board.changed` 永远到不了任何一个消费者。用户能看到的仍只有会话名册。

要补的不是"一个页面"，而是三件互相牵制的事：

1. 一个第二入口（底部 Tab），且不能把既有 Sessions 的内容与交互改坏，也不能让
   chrome（`dshChrome()` 自带的三个 sheet 状态）被挂两次。
2. 一套在手机形态下成立的看板读法。桌面是五列并排的 kanban；393pt 宽的屏上并排五列
   只能靠横滚，每列宽到读不了一句话。真实约束是"手机是扫读与触发的地方，不是重排的地方"。
3. 一条不出假成功、也不把"宿主没有这个能力"说成失败的写路径。§12.3 把拒绝语义全部留给
   宿主：手机端的任何本地判定都是一份第二裁决。

## Decision

**两个 Tab，各自一个 `NavigationStack`**（`RootView`）。Sessions 保持原样；Tasks 是新增。
Tab 徽章读"运行中卡片数"，由 `AppModel.boardRunningCount` 给：某张卡在 `running` 列，或
带一个未结算 execution，都算运行中——`run` 不改卡片所在列，只看列会漏数。chrome 仍由
`dshChrome()` 挂在**屏幕内容**上，外壳只拥有栈。

**看板是同一 socket 上的第二个 store**（`AppModel.makeStores`）。构造时立刻
`sessions.attachBoard(board)`：`BridgeClient.signals()` 只有一个消费者，这一行是
`board.changed` 唯一的通路。origin 改变时两个 store 一起重建，旧快照描述的是这台手机
再也读不到的 ledger。

**看板的读取条件是"配对完成"，不是"链路通了"**。第一次安装走的正是这条路径：socket 起来是
`live(false)`，几分钟后配对成功，同一条 socket 升级成 `live(true)`，`isLive` 全程不跳变。
只看 live 的话，Tasks tab 会在配对前发一次 `board.snapshot`、收到 `unpaired`（§12.2：能力
声明不能越权），然后停在一条"连接未配对"的错误条上直到重启——真宿主上实测到的就是这个。
所以两件事一起做：`canReachBoard` 要求 `link.isLive && paired`（fixture 除外），且 `paired`
由 false 翻 true 时重新 `load()`（成功读取同时清掉那条错误）。

**列表是一列卡片流，按列排序**（`BoardColumn.displayOrder` 是唯一的列顺序来源）。
顶部胶囊条是"切片"，不是搜索：All / To do / Running / Done / Failed / Archived，每个胶囊
带自己那一格的数量（数量从快照算，不随当前选中项变化）。归档不是列，是 query 开关
（`BoardQuery.includeArchived`），所以它由 store 过滤，客户端不再筛第二遍。

**手势与动作**：右滑 = 运行/重跑，左滑 = 归档（归档卡上换成恢复），长按 = 列菜单，
点 = 详情 sheet。运行判据逐字照宿主：`isArchived || hasOpenExecution` 不给按钮；
否则 `executions.isEmpty` → `run`，有历史 → `rerun`，文案用同一字段，保证词与动作不打架。
写进行中所有入口禁用，因为 `BoardStore.apply` 会本地拒绝第二次写并把它记成 errorMessage——
给一个只会产生错误条的按钮是假可供性。

**详情 sheet 只读宿主给的结论**：权限从 `permissionChoices` 取（含 isSelectable 与宿主
给的理由），模型与思考档位从 `modelOptions` / `effortOptions` 取，每次进设置区
`loadOptions()` 重取（§12.6 明令不得长期缓存这份 catalog）；排程只有三个预设加一个开关，
cron 语法由 `BoardSchedulePreset` 生成、从不手打；标签候选是全快照里去重过的名字加一个
新名字；子任务就地一格深入 + 深度门禁照 `maxSubtaskDepth` 陈述而不是发一个必被拒的写；
复核与执行历史只读。破坏性动作（归档/删除）走二次确认。

**列表重建用 `(revision, filter, applying)` 做键 + 120ms 尾延迟**。
`applying` 必须在键里：move / archive / restore / delete 的本地投影**不改 revision**
（投影改了版本就等于对宿主 ledger 编造一个断言，还会压掉证明写入的那次重取），只盯
revision 会正好漏掉两张最关键的帧——卡片在拇指下换列，以及它的回滚。尾延迟把一波
`board.changed` 的多次重取合成一次重算。

**DEBUG fixture 顶替 socket 的另一端**（`BoardFixture`），不是为了绕过 host，而是因为
模拟器上没有挂看板插件的宿主，而屏幕本身需要证据。它实现的是宿主自己的三条拒绝
（在跑的卡不给 launch、运行中的卡不给归档、空 patch 不算写），上面跑的是**发行版**
`BoardStore` 与**发行版**视图。

## Alternatives considered

**五列并排的 kanban（照抄桌面）**：否决。393pt 下五列只能横滚，每列约 80pt，标题读不全，
"扫一眼知道哪里卡住"这个目的直接失效。手机端真正要回答的是"哪些在跑、哪些失败、
下一件事是什么"，一列卡片流加一条切片条正好答这三个问题。

**用 `ScrollView + LazyVStack` 手写左右滑手势**：否决。垂直滚动里的 `DragGesture` 要么
吃掉滚动、要么要靠 `simultaneousGesture` 加轴向判断去猜，两条都在真机上出过事故；
`List` 的 `swipeActions` 是系统语义（含全滑触发、可访问性动作、与滚动的仲裁），而
`.listStyle(.plain)` + 内容实底卡片在外面看起来就是同一个卡片流。代价写在 Consequences 里。

**把看板塞进 Sessions 的第二段（一个列表两种卡）**：否决。两个世界的数据、写、错误语义
完全不同；同屏会让"我现在在哪"变成每次都要判断的问题，也让 `board.changed` 的刷新与
名册刷新互相触发。

**让手机自算权限上限、或允许手打 provider/model**：否决。§12.3 把模型目录定为唯一来源，
宿主自己的确认门禁只认人类在 board UI 的动作；手机端复算一次就是第二套裁决，且必然与
宿主漂移。

**排程给一个 cron 文本框**：否决。手机上没人能校对五字段表达式，宿主只会在往返之后拒绝。
三个预设（每天/每周/一次性）覆盖了手机场景，且把语法生成留在 `BoardSchedulePreset`。

**乐观 UI：写完立刻按自己的意图改缓存并给成功反馈**：否决。create / update / settle /
run 的本地形态在主机回包前不可知（`projecting` 对它们返回 nil），编造成功就是让操作者
以为事情发生了。只有 move / archive / restore / delete 有投影，失败必须回滚并显示宿主原文。

## Consequences

- `List` 而不是 `LazyVStack`：换到系统 `swipeActions`，代价是胶囊条只能作为列表的一行
  （不做吸顶）。`.plain` 与零行高让视觉上仍是卡片流；真正被放弃的是"自定义滑动露出的
  标签条"这种像素级自由。
- 详情 sheet 里"次级/破坏性"动作画成普通行（`SheetActionRow`），不是 `DSActionButton` 的
  glass 按钮：glass 按钮放进 `List` 行会渲染出来但丢掉轻点（实测：Force settle 与 Archive
  都点不动，换成普通按钮后 Force settle 立刻把那一轮结算掉）。主按钮（Run / Save / Create）
  仍是 `DSActionButton`，它们的 `.buttonStyle(.plain)` 路径在行里正常。
- 详情 sheet 用 `.listStyle(.plain)` 加系统分区头，行底色走系统底色而不是 `DSColor.surface1`。
  这是刻意的：一张 sheet 的每个分区头都是平台惯例，用令牌重画一遍会得到一个"像自绘但
  又不够自绘"的表面；画布与 chrome 仍走 `dsCanvas()` 与 `.dsGlass`。
- 胶囊条是列表里唯一的横向 `ScrollView`。竖向没有嵌套滚动。
- `-WhaleBoardFixture` / `-WhaleTab` / `-WhaleBoardOpen` / `-WhaleBoardWrite` /
  `-WhaleBoardEvent` 五个启动参数只在 DEBUG 编译；它们设置的都是 UI 已经拥有的状态，
  发布版一律走人手路径。`BoardWrite` 收一个 `BoardAction` 的线路 JSON，走同一条
  `BoardStore.apply`（同一份单写守卫、同一次投影与回滚、同一个幂等键），是"没有拇指也能发起
  一次看板写入"的唯一入口；`BoardEvent` 调的是 `BoardStore.noteEvent`——也就是会话 store 的
  信号循环调的那一个方法——用来验证落后重取，而不是假装收到过 socket 帧。
- 证据边界：本机自测时没有任何真桥（19387/19395–19398 全部 `000`），所以本地 UI 证据都是
  fixture 驱动的；真宿主上的渲染与"配对后重新载入"由协调者的隧道实跑复验（同一条链路上的
  `ACTION board.snapshot (load) -> revision 8, 5 task(s)`）。`board.changed` 经 socket 到达 store 的那一段由代码事实
  （`SessionStore.apply` → `board.noteEvent`）承担，没有被真桥跑过。
- 看板协议的往返、幂等键与落后检测归 [RemoteKit 测试](../../../../ios/README.md)，本次没有
  改动 `Remote/Sources/RemoteKit/**` 一行。