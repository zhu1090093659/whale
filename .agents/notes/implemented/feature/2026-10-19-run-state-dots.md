# Agent Note: 子代理 run 的状态是一枚点

Status: implemented

## Problem

同一个 run 在手机上有两处，两处各说一套：

- 「Subagent runs」表（[SessionToolbarSheets](../../../../ios/App/SessionToolbarSheets.swift) 的 `ThreadRow`）**没有任何记号**：状态只在元信息行里作为一个词出现（"settled"、"running"），五行并列时读者读的是五个词，而不是一眼能扫的形状。
- 转写里 spawn 卡下面的折页（[ToolCardView](../../../../ios/App/ToolCardView.swift) 的 `markSlot`）有记号，但词汇是自己的：running 是一个 `ProgressView`、failed 是一枚红色危险图标、settled 与 restored **都留空**——一个已知结局和一个未知结局长得一模一样。

桌面的 DSH Web GUI 已经用点表达同一件事：绿实心=完成、灰=异常结束、转圈=还在跑。

## Decision

**一枚共享记号 `RunStateDot`，两处都戴它；颜色由结局定，形状区分"有结论"与"没结论"。**

| 模型状态 | 记号 |
|---|---|
| `settled` | 绿实心（`DSStatusRole.ok`） |
| `running` | 绿转圈（`DSStatusDot` 的 `isSyncing`，即 `ProgressView`） |
| `failed` | 灰实心（`.neutral`） |
| `restored` | 空心灰环（新增的 `isHollow`） |

- 映射住在 [RunStateDot.swift](../../../../ios/App/RunStateDot.swift)，不进设计系统：设计系统是唯一一节不许学协议的地方（`DSFailure` 的注释立的就是这条）。设计系统只多了两件通用能力：`.bare` 尺寸档（10pt 点、10pt 槽，让行的布局自己给间距，不背 `regular` 那 18pt 的槽）与 `isHollow`（同一槽宽画环而不是实心）。
- 「Subagent runs」行的点与名字同在一行、`firstTextBaseline` 对齐；元信息行照旧写状态词。
- 转写折页的 `markSlot` 换成同一枚 `RunStateDot(size: .small)`，16pt 槽宽与 `.clipped()` 原样保留——点宽了会顶到标题，而标题的边就是那个槽的意义。
- 状态词不再有第二份表：`SessionToolbarSheets` 里那张 `word` 映射删掉了，两处都用 `SubagentThread.State.rawValue`（两者逐字相同）。

## Alternatives considered

- **只给列表加点，转写不动**。被否（用户当场选的另一项）：同一个 run 两处一个有点一个没点；而且转写里 settled 原本留空，等于"结束了"在那个位置没有记号。
- **让 `DSStatusDot` 直接认 `SubagentThread.State`**。被否：设计系统会因此依赖 RemoteKit 的会话模型，上面那条边界就破了。
- **新造一套"结局"枚举**（finished / running / failed / unknown）。被否：`SubagentThread.State` 本来就只有这四档，再加一层词汇，`state` 与 `outcome` 迟早互相漂移。
- **`restored` 也画灰实心（与 `failed` 同形）**。被否（未采纳）：空心环说的是"我没看见它怎么结束"，与"它失败了"是两句话，同一个形状会把后者冒充前者。
- **只在点里表达状态、去掉状态词**。被否：设计系统的规矩是状态绝不只靠颜色（`DSStatusRole` 的注释），而且 VoiceOver 靠那些词说话。

## Consequences

- **`failed` 现在有两种颜色**：点是灰的（本条定的），元信息行那个词与转写标题仍是 `DSColor.danger` 的红（既有语义）。这是本轮**特意没动**的一处：把字色也改成中性是另一行决定，记在这里以免被当成遗漏。
- VoiceOver 的句子没有变化：点对 VoiceOver 沉默（`accessibilityHidden`），状态词仍在行上，所以 [2026-10-18-ios-session-header-and-background-jobs.md](../feature/2026-10-18-ios-session-header-and-background-jobs.md) 与 [2026-10-19-subagent-runs-list-opens-the-run.md](../bug-fix/2026-10-19-subagent-runs-list-opens-the-run.md) 里关于这两处的断言不受影响。
- 工程文件是逐文件列举的（`Remote/project.yml` 只按目录收 `App`），新增文件后跑了 `xcodegen generate`；`project.pbxproj` 的 diff 只有新文件那 4 行。
- **设备证据只覆盖一档**：`docs/evidence/runs-sheet-dot-fixture.png` 是 `-WhaleThread 1 -WhaleSheet threads` 拍下来的 settled 绿点。running / failed / restored 走同一段代码、同一个组件，但本轮没有各自的设备截图——仓库里没有、也不该造一个能产出 running 的假 fixture。
