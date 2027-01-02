# Agent Note: 会话页卡顿的来源与行样式整理

Status: implemented

## Problem

宝宝在 iPhone 17（Debug 安装包，1.0.2 (7)）上反馈会话界面观感差、点开与滚动发涩。观感上三处最明显：顶部导航把宿主名、运行中胶囊与标题堆成两行，标题被挤到截断；记录分组行（「代码 等 N 项」「思考过程」「子代理已停止」）右端常叠两个图标（折叠箭头 + 外链），有的套卡片有的不套，边框时有时无；思考过程与正式回复同字号同颜色，正文层级分不出来。

性能上量到主线程上的线性重算。`SessionDetailView.transcript` 每次 body 求值都会新建 `ActivityLayout`，里面每行都对整段文本做 `row.text.contains("<type>image</type>")` 与 `InjectedContext.isInjected`。DEBUG 下 4000 行的合成会话（每行 1–2 KB 文本）实测：`ActivityLayout` 40.3 ms，其中仅 `contains` 一项 51 ms（进程行才走到它，所以总耗时略低）。流式每个 flush、每次滚动触发 `@State` 写（`scrollTurnIndex`、`atTail`、`follow` 等）都会让整页 body 重算一次，连带这份 40 ms。`SessionWork` 只要 0.5 ms，不是瓶颈。打开/切换会话时 `paintCachedTranscript` 与快照落地各写一次 transcript，同样按新会话行数付几次线性成本。

## Decision

**把线性派生从 body 里搬走，并让逐行检查不再扫全文。** `SessionDetailView` 新增 `SessionPageDerived`（非 `@Observable` 的引用类型，存于 `@State`），以 `SessionStore.transcriptRevision`（每次 transcript 写入递增，新增只读访问器）、会话 ID、工作区根、上下文显示档、运行态、提问 callID 列表、线程与话题线程列表为键，缓存 `SessionWork`、`ActivityLayout`、话题线程挂点、`attached` 与 callID→线程映射；键不变时 body 求值只读缓存。

逐行检查改为字节快路径：`OffloadedImages.mentionsImage` 用 `memmem` 在连续 UTF-8 存储上找 `<type>image</type>`（非连续存储回退 `String.contains`），`OffloadedImages.segments` 与 `ActivityLayout` 共用它；`InjectedContext.isInjected` 先看 sourceKind 映射，再对首字节做门（已知前缀只以 `<`、`T`、`C`、`A`、`[` 开头，非 ASCII 首字符只有在是 Unicode 空白时才回落到完整判定），普通中文/英文行直接返回 false。

**滚动状态移出 `@State`。** `follow`、`atTail`、`passedTopReach`、`operatorScrolling`、`scrollTurnIndex`、`transcriptIsScrollable` 收进 `TranscriptScrollState` 引用类型，滚动相位、尾部阈值、回合边界的变化不再让整页失效；只有「跳到最新」按钮的显隐需要渲染，单独放 `@State showsJump`，由 `syncShowsJump()` 在 `follow` 变化处同步。

**行样式统一为一条规则：分组与正文用平坦行，卡片只给工具输出与用户气泡。** 顶部导航把标题放第一行，宿主名与运行态（小圆点 + 文字，不再用胶囊徽章）放第二行的弱化元信息；`ActivitySummary` 去掉行尾的外链按钮，整行折叠，展开后在底部给「查看完整过程」文字链接；`SubagentDisclosure` 去掉行尾外链按钮与卡片底，展开后在详情底部给「打开对方会话」，并删掉子代理详情里重复的缩进；`SubagentThreadView` 改为标题 + 状态一行、事件数/耗时一行（去掉重复的「子代理运行」标签）；助手正文不再套卡片，用户消息保留 `accentSoft` 气泡，思考过程正文降到 `.l3` + `secondaryLabel`，步骤摘要也用 `.l3`。

## Alternatives considered

- **只加缓存不动逐行扫描。** 流式每个 flush 都改 transcript，缓存必失效，仍按 40 ms 付一次；只解决滚动而不解决运行时刷新。落选。
- **只做逐行扫描优化不做缓存。** 滚动触发的状态写、roster 更新等与 transcript 无关的 body 求值仍会重算整份布局。落选。
- **把 `ActivityLayout` 改成增量维护。** 分组依赖回合边界与相邻行，增量失效面大且要跨 SessionStore 状态；先把单次成本降到 4 ms 并缓存，已足够。落选。
- **保留卡片、只统一边框。** 宝宝反馈的是分组行与卡片整体观感；统一为平坦行并把外链动作收进展开区，比继续调卡片样式更少歧义。落选的是保留原布局。
- **给思考过程保留正文大字号。** 与助手回复同字号正是层级不分的原因。落选。

## Consequences

- 合成 4000 行（DEBUG）读数：`ActivityLayout` 40.3 ms → 4.3 ms（`mentionsImage` 51 ms → 2.3 ms；`isInjected` 3.5 ms → 0.76 ms）。滚动时的状态写不再让整页 body 求值；与 transcript 无关的刷新只读缓存。
- 新增回归：`OffloadedImages.mentionsImage` 与 `String.contains` 同结果；`InjectedContext.isInjected` 与 `parse != nil` 在 Unicode 空白前缀、中文正文等形状上保持一致（`InjectedContextTests` 的 shapes 表新增 4 例）。
- 测试：受影响套件 19 例通过；全量 `swift test` 1150 例里 `BoardStoreTests.concurrentUpdatesQueueSeriallyInsteadOfBeingSwallowedByApplying` 与 `DirectUpgradeTests` 的 relay 升级用例仍在整套并行时偶发超时，单独跑通过（同步 origin/main 前已复现，不是本次引入）；`make structure`、`make alignment`、`make release-test` 通过。
- 真机：iPhone 17 安装 Debug 构建并截图核对顶部导航、折叠/展开分组、助手/用户/思考正文；滚动、流式刷新与开关会话的手感以实际使用为准，未做 instruments 采样。
- 本次不上传 TestFlight：Build 7 已上传 App Store Connect 并在处理阶段，发布轮询已停，出口合规未答，内部组暂不可装。
