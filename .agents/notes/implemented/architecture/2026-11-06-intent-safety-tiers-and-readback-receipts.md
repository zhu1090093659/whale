# Agent Note: App Intent 按宿主副作用分两档，停止动作以名册回读签发三态回执

Status: implemented

## Problem

系统级入口（锁屏、Siri 语音、快捷指令自动化、实况卡与灵动岛按钮）把触发一个动作的门槛压到了「口袋里喊一句」或「锁屏上碰一下」。这在带来便利的同时放大了三类风险：

1. **误触代价不对称。** 仓库目前共有七个 App Intent（[WhaleIntents.swift](../../../../ios/App/Intents/WhaleIntents.swift)、[WhaleShortcuts.swift](../../../../ios/App/Intents/WhaleShortcuts.swift)）：「在跑什么」「打开会话」「发一句话」「停止运行」「新建会话」「回答待答提问」与「批一次审批」（`ResolveApprovalIntent`）。前两个即使误触两次也只读名册或切回前台，宿主毫发无损；后五个一旦误触，就会往会话里塞入消息、打断正在跑的回合、凭空建出新会话、或替人答掉提问与审批。由于锁屏、Siri 与自动化能以完全相同的低门槛触达每个动作，安全边界不能按「从哪个入口进来」划分，必须按动作本身对宿主的副作用划分。
2. **「帧已发出」不等于「宿主已生效」。** 参考实现 poki 的真机实测教训表明：44 次点击里有 3 次丢失，而客户端每次拿到的发送返回值都是 `sent=true`。在无线弱网或中继链路上，WebSocket 写帧成功乃至收到单次请求返回，都不能证明宿主上的回合真的已经停下；若直接向人报「已停止」，用户会误以为后台任务已经终止而离开现场。
3. **灵动岛展开态也需要停止入口，但扩展进程没有 socket。** 此前 [docs/plan-ios-platform.md](../../../../docs/plan-ios-platform.md) 在 §6 状态表里记为「灵动岛刻意无按钮」（见 [早期生态接入记录](../feature/2026-10-21-ios-platform-integration.md)）。继锁屏实况卡通过 App Group 请求文件交接落地打断按钮后（见 [外部通道决策记录](../feature/2026-10-31-external-channel-decisions.md)），灵动岛展开态同样需要挂上「停止」按钮，且必须严守「扩展不建第二套传输、不读凭据」的进程边界（见 [App Group 唯一通道记录](2026-10-21-app-group-is-the-only-channel.md)）。

## Decision

在零协议改动（不新增协议方法、不新增能力名、minor 版本号不动）的前提下，在 [ActionSafety.swift](../../../../ios/Sources/RemoteKit/ActionSafety.swift) 中冻结动作安全分层表、三态回执模型与停止回读校验器（单测见 [ActionSafetyTests.swift](../../../../ios/Tests/RemoteKitTests/ActionSafetyTests.swift)），并将灵动岛展开态的「停止」按钮接入同一套 App Group 文件交接与回读链路（规格同步更新于 [docs/plan-ios-platform.md](../../../../docs/plan-ios-platform.md) §5.1、§5.3 与 §6）。

1. **按宿主副作用分两档（`ShortcutTiers.table`），写档强制 `requestConfirmation`。**
   - **判据**：重复误触或在错误时刻执行后，宿主状态保持原样的动作归为只读档（`readOnly`）；事后能从宿主侧观察到状态改变（发出消息、打断回合、新建会话、替人回答提问或批复审批）的动作归为写档（`write`）。
   - **分层表**：七个动作逐一登记在 `ShortcutTiers.table`——只读档为 `running`（在跑什么）、`openSession`（打开会话），免确认直接执行；写档为 `sendMessage`（发一句话）、`stopSession`（停止运行）、`createSession`（新建会话）、`answerQuestion`（回答待答提问）、`resolveApproval`（批一次审批），一律经系统 `requestConfirmation` 确认弹窗后才执行。`ShortcutTiers.tier(of:)` 对任何未在表中登记的动作默认返回 `write`，确保漏配时落在安全一侧。
2. **回执分三态（`ActionReceipt`），内部状态名永不露给用户。**
   - `not_sent`（代码枚举 `.notSent(ShortcutFailure)`）：未配对、未连上、开机后未首次解锁、或宿主当场拒绝该帧，手机侧没有成功发出动作；
   - `unknown`（代码枚举 `.unknown(Doubt)`）：动作帧已发出（或发送超时），但随后的回读读不到结果（`.unreadable`），或回读显示会话仍在运行（`.stillRunning`，即停止没有生效）。**处于 `unknown` 时绝不自动重放**；
   - `completed`（代码枚举 `.completed(Completion)`）：执行前回读已确认本来就没在运行（`.nothingToDo`，什么都不发），或执行后回读确认 `agentRunning` 已变为 `false`（`.confirmed`）。
   - `not_sent`、`unknown`、`completed`、`notSent` 等内部代码名只作文档与测试术语，`stopSentence(name:)` 生成的中文用户文案绝不包含上述标识符（由 `ActionSafetyTests.sentencesNeverShowTheStateNames` 校验）。
3. **停止动作走「前置读 → 发中断 → 0.8s 延后回读」（`StopVerifier`）。**
   - 执行 `session.interrupt` 前先读一次 `session.list` 中目标会话的 `agentRunning`；若本来就为 `false`，直接返回 `completed(.nothingToDo)`（文案：「`<会话名>` 本来就没在运行，什么都没做。」），不发任何网络帧；
   - 发送 `session.interrupt`，若遇非超时错误则返回 `not_sent`；若发送本身超时（`.timedOut`），因帧可能已在途或已达宿主，不重发而直接转入回读；
   - 发出后等待约 0.8 秒（`settle = .milliseconds(800)`），再读一次 `session.list` 中该会话的 `agentRunning`：变为 `false` 才返回 `completed(.confirmed)`（文案：「已停止 `<会话名>` 的运行。」）；仍为 `true` 则返回 `unknown(.stillRunning)`（文案：「停止没有生效：`<会话名>` 仍在运行。」，实况卡上同步写「停止没有生效」）；回读失败或找不到会话则返回 `unknown(.unreadable)`（文案：「停止已发出，但读不回结果，不确定 `<会话名>` 是否停下；没有重发。」）。
4. **灵动岛展开态挂上「停止」按钮，复用锁屏实况卡的 App Group 文件交接。**
   - 灵动岛展开态在满足单主体判定（`SessionActivityInterrupt.target`：卡片未过期、`phase == .running`、`runningCount <= 1`、`rows.count <= 1`）时渲染「停止」按钮，触发 Widgets 扩展内的 [InterruptSessionIntent.swift](../../../../ios/Widgets/InterruptSessionIntent.swift)（`LiveActivityIntent`）；
   - 扩展进程只调用 `LiveInterruptStore().write(sessionID:)` 往 App Group 的 `live-interrupts/` 写入单条请求文件并以 `.foreground(.immediate)` 拉起主 App，主 App 由 [LiveInterruptDrain.swift](../../../../ios/App/Intents/LiveInterruptDrain.swift) 按 at-most-once 语义排空后交给 [IntentRuntime.swift](../../../../ios/App/Intents/IntentRuntime.swift) 执行停止与回读。

## Alternatives considered

**只信宿主回包（收到发送返回或单帧 ACK 即报「已停止」）。** 落选：poki 的真机实测（44 次点击丢 3 次，而每次调用均返回 `sent=true`）已经证明传输层写帧成功乃至单次请求返回都不等价于宿主状态机已完成状态迁移。只信回包会把「帧已离手但回合仍在跑」谎报成「已停止」，违背本仓实况卡与快捷指令「不替未知状态撒谎」的底线。

**未知结果自动重放（回读超时或读回 `stillRunning` 时自动重发动作帧）。** 落选：写档动作（尤其是发消息、新建会话、回答提问与批复审批，乃至用户已切走后的延迟打断）天然不具备无副作用的盲重放安全性；网络抖动或回读超时时，前一条帧可能已在宿主排队生效，盲目重放会导致重复发信、重复建会话、或打断用户刚刚新起的一轮回合。因此 `unknown` 态的铁律是「如实告知不确定、绝不重放」，把是否再按一次的决定权留给人。

**给灵动岛按钮直连 socket（在 Widget Extension 进程里直接读 Keychain 并拨 WebSocket 发 `session.interrupt`）。** 落选：直接违反 [docs/plan-ios-platform.md §2](../../../../docs/plan-ios-platform.md) 与 [App Group 唯一通道记录](2026-10-21-app-group-is-the-only-channel.md) 的架构红线——连接与凭据只活在主 App 进程里，扩展绝不构造 `BridgeClient` 或 `SecretStore`。若让灵动岛按钮在扩展内自拨 socket，不仅要把凭据暴露给扩展进程，还会引入生命周期受 WidgetKit 严苛裁剪的幽灵短连接。复用锁屏卡已有的 `LiveInterruptStore` 请求文件交接 + 主 App 排空，让扩展保持纯文件写入。

**按触发入口（锁屏 vs App 内 vs Siri）而不是按动作本身分档。** 落选：同一个 `AppIntent` 会被 Siri 语音、锁屏小组件、快捷指令面板与自动化脚本无差别调用，在入口处做特判既漏得掉自动化分支，也会让同一动作在不同表面的确认行为不一致；把分层表钉在 `ShortcutAction` 上并用单测遍历 `ShortcutAction.allCases`，才能保证新动作不会逃过分类。

## Consequences

- **单测与门禁覆盖**：[ActionSafetyTests.swift](../../../../ios/Tests/RemoteKitTests/ActionSafetyTests.swift) 校验了 `ShortcutAction.allCases` 七个动作的分层完整性、停止前回读已空闲不发帧、停止后回读 `stillRunning` 报「停止没有生效」、回读不可读报 `unknown(.unreadable)` 且只发一次中断、发送超时转回读不重放、以及全部五种分支的中文文案不泄漏内部状态名。
- **停止动作延迟增加约 0.8 秒**：每次真正发出 `session.interrupt` 的停止动作都会多等一次 800 ms 的 `settle` 窗口再读 `session.list`，用不到一秒的确定性等待换取回读确认。
- **未证明边界（严禁写为已验证）**：灵动岛展开态「停止」按钮与真机停止回读的真机证据尚未取得；本机当前没有可用 iPhone 模拟器，编译与单元测试通过不等于真机通过。锁屏与灵动岛上的按钮点击交接、`requestConfirmation` 在 Siri/锁屏下的真机弹窗表现、以及真机链路上的停止回读时序，均保持为「未证明」。
