# Agent Note: 会话过程组随流式抖动与会话窗口跟随

Status: implemented

## Problem

在 iPhone 17 上打开正在流式输出的子代理会话时，屏幕一直在闪：一帧是过程组展开（含思考窗口），下一帧是整组折叠，再下一帧又展开。帧差分析里两组状态交替出现（约 460 KB 的折叠帧与 600–690 KB 的展开帧轮换）。用临时探针按每次视图求值记录状态，看到 `ActivitySummary.expanded` 与 `activity.isRunning` 在 `rows=93 → 94 → 139 → 140` 这些变化上反复 false/true。

根因在 `ActivityLayout`：`live` 集合只收「此刻 `streaming == true` 的行或 card 处于 running 的行」，而一组过程是否算「运行中」只看 `live` 是否命中成员（`TranscriptActivityRun.isRunning`）。一次流式回复里，工具结果落地、流式标志被 settle 的瞬间，尾巴上没有任何行是 streaming，也没有 card 在 running，`live` 就空了，组立刻判定为已结束而折叠；下一次增量一到又重新展开，如此反复。折叠/展开还改变整页内容高度，配合底部对齐的滚动锚点，整块记录上下跳动。

另一个问题是思考内容的「框内向下流动」消失：同步进来的 `ActivityLayout` 把一回合里的思考与工具合成一组，组内步骤按倒序（最新在上）铺开，共享的 `ActivityWindow` 固定朝顶部滚动；正在变长的思考文字只会从头开始被截断，看不到新的末尾。同时思考正文用 `DSMarkdown`（MarkdownUI）整段重建，流式时每帧重排，不如助手正文的 `DSProseBlocksView` 快路径。

## Decision

**运行中的组看「是否还在这个回合的未完成尾巴里」，而不是看这一刻有没有行在 streaming。** `ActivityLayout` 在原有的反向扫描里把 `tail == true` 经过的行收进 `tailPhaseIDs`；`TranscriptActivityRun` 新增 `tailActive: Bool`，`isRunning` 变为 `tailActive || members.contains { liveIDs.contains($0.id) }`。`live` 与 `liveIDs` 含义不变（逐行的 spinner 和思考步骤的自动展开仍只看真正的流式行）。一旦助手正文落在组之后，反向扫描的 `tail` 立刻关闭，组照旧在回合过程结束时不收起用户没有手动打开的内容。

**组内按时间顺序排列，窗口跟随底部。** `ActivitySummary` 与 `ActivitySheet` 都改回 `ForEach(activity.members)`（最新在下、追加不重排），`ActivityStep` 的 `last` 改判 `members.last`。`ActivityWindow` 去掉 `newestStepID` 的反向模式：live edge 永远放在内容末尾，滚动锚点、默认锚点与 `contentSize` 变化时的跟随都指向 `.bottom`，上翻仍会暂停跟随。思考正文改用 `DSProseBlocksView(..., streaming: item.streaming, color: secondaryLabel)`（`DSProseRunView` / `ProseRunText` 增加 `color` 参数并进入缓存 key），和助手正文共用同一套增量快照与 TextKit 文本视图。

**短内容保持底部对齐。** 试过把短内容的对齐改成顶部（`defaultScrollAnchor(.top, for: .alignment)`），结果内容少时屏幕下方留出一大片空白，看起来更别扭，已回退为原来的 `.defaultScrollAnchor(.bottom)`：短记录贴着输入区上方，内容变高时向上长，滚动到可视区后再跟随尾部。

## Alternatives considered

- **把 `isRunning` 判断改成「回合运行中就算运行」而不管组的位置。** 那样历史回合里的所有过程组都会一直显示为运行中。落选；只认当前回合的尾部阶段。
- **保留倒序步骤，只在窗口底部加一个跟随锚点。** 新步骤仍插在最上方，整组内容每次追加都要重新排序、重排位置，闪烁的观感不会消失。落选。
- **把思考内容继续留在 `DSMarkdown`。** MarkdownUI 每帧重建整段视图，流式时既贵又抖，也不支持把文字染成次要色。落选。
- **短内容顶部对齐（本次实现过又回退）。** 见上，留下的大片空白更显眼。落选。

## Consequences

- 组不再在两次增量之间反复折叠/展开；8 帧连续截图里组保持展开，帧差只出现在 spinner 与文字尾部。
- 思考与步骤按时间向下追加，思考窗口在流式期间跟随底部，恢复「框内向下流动」；上翻暂停、回底继续的规则不变。
- 新回归：`SessionWorkTests.activeTurnKeepsTheTailRunRunningBetweenDeltas` 钉住「回合仍在跑、尾巴行已 settled 时组仍算运行中，助手回复到达或回合结束后不再算」。
- 真机：iPhone 17 安装 Debug 构建并截图核对布局、折叠状态与滚动跟随；未做 instruments 采样。

## Follow-up（2027-01-02 真机复验）

- **外部发起的回合不刷新 turnRunning。** 用桥（或桌面端）给当前会话发提示词时，`turnRunning` 只在本地发送路径里被置真，所以该回合的增量一直在流、`turnActive` 却仍是 false：过程组不自动展开、思考窗口不跟随。`SessionStore.foldSessionDelta` 现在在收到 text / reasoning / toolCall / toolResult 增量时调用 `noteLiveTurn(for:)`，置 `turnRunning = true`、`busy = true`、`turnActivity.openTurn` 与 `syncTurnWatch()`；`turn-end` 仍按既有逻辑结束回合。
- **空白页防护。** `transcript()` 的空态判断改用 `SessionPageDerived.Value.rowCount`（布局真正使用的行数），当视图不是当前选中的会话时显示加载/无记录状态，而不是画出空列表。
- 复验：在 iPhone 17 上打开这个长会话，用桥发提示词让主代理派子代理并流式等待，连续截 31 帧（约每 1 秒一帧）。无空白帧；回合运行时过程组保持展开并带 spinner、思考正文在窗口内随增量更新；助手消息落地后按设计收起；静默间隔里相邻帧像素差为 0（无折叠/展开交替）。

## Follow-up（2027-01-02 公开快照 CI 修复）

- **外部回合首帧的看门狗相位。** `foldSessionDelta` 原先先 `noteTurnWatchActivity(delta)` 再 `noteLiveTurn(for:)`；后者的 `openTurn` 会把刚记下的 `lastDeltaAt` 与工具调用清空，外部发起的回合首帧之后静默仍报 `waitingForFirstOutput`，`TurnWatchTests.storeWatchLifecycleAndSuppression` 在 GitHub Actions 上失败。改为先 `noteLiveTurn` 再记活动，首帧文本/工具调用分别保持 `writing` / `runningTool`；补 `externalToolCallOpensTheTurnAndKeepsTheCall` 钉住外部工具调用首帧。
- **Android 会话菜单渲染测试。** `conversationMenu` 仍按旧结构在「会话」页等「搜索全部会话」，而该入口已随菜单分段移到「工具」页；测试改为先在「会话」页等「跳转到指定回合」，切「工具」页后再查「搜索全部会话」与「定时任务」。本机无 JDK 17 与 Android SDK 35，Android 单测未在本地运行。
