# iOS 遥控器 · 跟系统生态接起来（v1，已交付：P0–P3，P4 见 §6 的实施状态）

本文回答一个问题：手机端怎样才算**真的长在 iOS 上**——灵动岛、锁屏、小组件、快捷指令、控制中心、分享、通知，各自能承受到什么程度，先后顺序是什么，代价在哪。

结论在 §1，能直接用的证据在 §3，顺序在 §6，会挡住整条路的假设在 §7。决策记录见 [Agent Note](../.agents/notes/implemented/feature/2026-10-21-ios-platform-integration.md)。

## 1. 结论

1. **今天的 Whale 在系统层等于不存在。** `Remote/` 只有两个 target（应用与 UI 测试），没有 URL scheme、没有 App Intent、没有扩展、没有通知——`grep -rn 'AppIntent|WidgetKit|ActivityKit|CFBundleURLSchemes|onOpenURL|UIApplicationShortcut|BGTaskScheduler|UNUserNotification' Remote/` 零命中（2026-10-21）。所以"灵动岛、小组件、快捷指令"今天缺的不是几行代码，是**入口本身**。
2. **真正的杠杆只有一条：把"会话正在发生什么"从"我得先打开 App 才看得见"变成"系统替我看着"。** 这件事的上限被一条已冻结的决定划死：**socket 只在 App 活着的进程里**——[Info.plist](../ios/App/Info.plist) 明确不申 `UIBackgroundModes` 并写了理由，[WhaleApp.swift](../ios/App/WhaleApp.swift) 在 `scenePhase` 变化时主动断链重连。于是任何系统入口的数据都只有三种保质期（§4）。
3. **因此分两个世界，不要混进一个里程碑：**
   - **不需要推送、不需要后台的世界**：快捷指令与 App Intents、Siri、Spotlight、图标快捷方式、锁屏与主屏小组件、控制中心、Live Activity 与灵动岛、分享扩展。**今天就能全做，协议一个字都不用改。**
   - **必须付账的世界**：手机不在前台时还要有"它结束了""它在等你答"这种新事实进来。只有 APNs 能做到，代价是账号密钥、宿主侧发送器、协议新章节，以及**会话内容从此可能经过 Apple 的服务器**。
4. **入口的面积按信号的紧迫度分配，不按实现难度。** L0（两分钟内必须有人）> L1（正在跑）> L2（刚结束）> L3（闲逛）。今天 L0 只有一张屏内卡片，离开 App 就完全不可见——这是最大的一处断点（§3.3）。

## 2. 非目标

- 不改"socket 只在进程里"这条架构事实（要改就必须先改写 [Info.plist](../ios/App/Info.plist) 里那条否决性注释，见 §5.5 备选）。
- 不在 iOS 侧造第二份会话状态；不在扩展里放第二份传输实现。宿主是唯一权威，`RemoteKit` 是唯一客户端。
- 不做没有语义支撑的 Siri 领域认领（`AssistantIntent(schema:)` 只在真的对得上时才用，§5.6）。
- 不为这件事做 iPad 布局、Watch 应用、Handoff。

## 3. 核实结论（本机，2026-10-21）

### 3.1 平台侧：API 在不在，用哪一个

本机 SDK `iPhoneOS27.0.sdk`，应用部署目标 **iOS 26.0**（`Remote/project.yml`）。下面每一条都是从本机 `*.swiftinterface` 里读出来的行号，不是记忆：

| 能力 | 证据（本机 SDK 行号） | 用途 |
|---|---|---|
| Live Activity 请求可以带样式与提醒配置 | `ActivityKit.swiftinterface:68` `request(attributes:content:pushType:style:alertConfiguration:start:)`（iOS 26 起） | 灵动岛与锁屏的实况卡 |
| 实况卡可以「到期即旧」 | `ActivityKit:408-412` `ActivityContent.staleDate` | 死了的"正在跑"不许继续撒谎（§5.1） |
| 实况卡上的按钮能在 App 进程里跑意图 | `AppIntents:257` `LiveActivityIntent : SystemIntent` | 在灵动岛上直接「停止」/「回答」 |
| 实况推送令牌 / 是否允许实况 | `ActivityKit:124` `pushTokenUpdates`、`:542` `areActivitiesEnabled` | 推送那条路的地基 |
| 小组件、锁屏配件、可交互按钮 | `WidgetKit:64` `AppIntentConfiguration`、`WidgetKit:471` `ControlWidgetTemplate` 修饰符 | 主屏/锁屏小组件 |
| 控制中心控件 | `WidgetKit:494` `AppIntentControlConfiguration` | 控制中心一格 |
| 快捷指令与 Siri 短语 | `AppIntents:10728-10729` `AppShortcutsProvider.appShortcuts` | 零配置就有入口 |
| Spotlight 与 Siri 词表 | `AppIntents:2609` `IndexedEntity` | 搜会话名直接进会话 |
| Siri 语义领域 | `AppIntents:20` `AssistantSchemas`、`:192` `@AssistantIntent(schema:)` | 见 §5.6，需先核实有无合适领域 |

设备当前锁屏（`devicectl` 只回型号 iPhone 17、状态 `unavailable`），所以**实际系统版本本轮未读到**；可用性的下限由部署目标 26.0 与上表共同保证，但真机行为一律要在 §7 里逐条验。

### 3.2 客户端侧：现成的三个钩子

- **跳转钩子已经在**：`AppModel.pendingSessionPush` 被 `RootView` 的 `onChange` 拿去 push 到 `sessionPath`（`RootView.swift:67`）。深链、意图返回、小组件点击、通知点开全都接这里，不需要新造导航。
- **时机钩子已经在**：`WhaleApp` 用 `scenePhase` 调 `store.foregrounded()/backgrounded()`——这正是写快照、开合实况卡、排本地通知的唯一时机点。
- **锁屏也读得到凭据**：token 的可访问性是 `kSecAttrAccessibleAfterFirstUnlock`（`SecretStore.swift:34`）。所以被系统在锁屏状态下拉起的意图**仍然连得上**；"锁屏上点一下就真能发出去"这件事成立，前提就在这里。

### 3.3 协议侧：数据够不够

| 紧迫度 | 信号 | 出处 |
|---|---|---|
| L0 | `approval.request`：**无人应答两分钟按 `unavailable` 处理，沉默等于拒绝** | 协议 §3 |
| L0 | `question.request`：timed ask 带 `expiresAt`（epoch 毫秒），阻塞式提问永不过期 | 协议 §11.1 |
| L0 | 离线期间被结算的提问：`question.list` 对账 | 协议 §24 |
| L1 | `session.list[].agentRunning` 与 `updatedAt` | 协议 §2、§9 |
| L2 | `session.delta` 的 `turn-end`（`reason` 非 `completed` 即异常结束） | 协议 §3 |

**P0-P3 需要的每一个字段今天都在线路上。** 唯一要写新协议的只有推送（§5.5）。

## 4. 三种保质期

| 类 | 含义 | 谁受得了 |
|---|---|---|
| **A** 进程活着才更新 | 用户正在 App 里，或刚切走几十秒 | 实况卡的即时更新 |
| **B** 快照 | App 上次活着时写下的一份事实（App Group 文件） | 小组件、控制中心、分享扩展的会话选择 |
| **C** 只能靠推送 | App 已不在进程表里，还能有新事实进来 | 通知、实况卡的结束态与新的 L0 |

一句话：**没有 C 类，所有系统入口的上限是"我上次看它的时候"；有 C 类，才有"它现在出事了"。** 诚实的 B 类呈现必须带绝对时间与"截至"措辞——"3 分钟前"是真话，"正在跑"可能是假话。

## 5. 入口逐条

### 5.1 Live Activity + 灵动岛（用户第一个点名的）

- 紧凑态：鲸鱼字形 + 系统自绘计时（`Text(timerInterval:)` 不耗 App 的更新预算）。
- 展开态：会话名 / 当前状态行 / 计时或运行数 / **「停止」按钮**（当且仅当单会话在跑、主体唯一时出现；复用锁屏实况卡已有的 App Group 请求文件交接——扩展侧 `InterruptSessionIntent` 只往 `live-interrupts/` 写请求文件并拉起主 App，不在扩展进程里直连 socket，主 App 排空后走 `IntentRuntime` 的 `session.interrupt` 与停止回读路径；按钮与停止回读的真机验证当前为**未证明**）。
- L0 专用形态：提问头行 + 前两个选项 + 「打开」。这是"两分钟沉默等于拒绝"唯一可能的解药。
- 诚实机制：`ActivityContent(state:staleDate:)`。到期后系统把内容标旧，而不是让一张死了二十分钟的卡继续显示"正在跑"。
- **上限**：无推送时，结束态与**新的** L0 永远不会自己出现（B/A 类）。
- **代价**：Live Activity 的 UI 必须长在 widget extension 里，需要新 target + App Group。**这条跳不过去**，所以「只做灵动岛」不是一个更小的方案。

### 5.2 小组件（锁屏配件 / 主屏）

- 锁屏：圆形=在跑数；矩形=前两条（在跑优先，其次在等你答）；内联=一句话。
- 主屏：小/中号，名册头几条 + 点击深链到会话。
- 交互：iOS 17 起 widget 里的 `Button(intent:)` 能跑意图，"停止"这类单步动作可以不进 App。
- **上限**：B 类。时间线刷新是系统按 15 分钟量级调度，不是实时。
- 内容口径：只放"工作区短名 / 会话名 / 状态 / 截至时刻"，不放正文（与 §5.5 同一条隐私口径）。

### 5.3 快捷指令 / App Intents / Siri / Spotlight / 控制中心

动作面（仓库实有七个 App Intent，全部只调**已有**协议方法，零协议改动）：`在跑什么`（`RunningSessionsIntent`）、`打开会话`（`OpenSessionIntent`）、`发一句话`（`SendMessageIntent`）、`停止运行`（`StopSessionIntent`）、`新建会话`（`CreateSessionIntent`，工作区 + 预设 + 首条消息）、`回答待答提问`（`AnswerQuestionIntent`）、`批一次审批`（批准/拒绝，`ResolveApprovalIntent`）。

- `AppShortcutsProvider` 预置短语，用户零配置就有入口；`IndexedEntity` 让会话进 Spotlight 与 Siri 词表；`AppIntentControlConfiguration` 给控制中心一格；主屏长按图标再挂两三个静态快捷方式（Info.plist，成本极低）。
- **上限**：意图跑在 App 进程里，有执行时限（未实测）。必须把"未配对/离线/宿主没上班"做成对话框，不许转圈。
- **代价**：P0 阶段**一个新 target 都不用加**（意图定义在 App target 内即可）；只有控制中心控件需要 widget extension。

### Intent 安全分层与回读回执

本节规则与代码实现冻结于 [ActionSafety.swift](../ios/Sources/RemoteKit/ActionSafety.swift)（单测见 [ActionSafetyTests.swift](../ios/Tests/RemoteKitTests/ActionSafetyTests.swift)），取舍与放弃项见决策记录 [Agent Note](../.agents/notes/implemented/architecture/2026-11-06-intent-safety-tiers-and-readback-receipts.md)。全程**零协议改动**：不新增协议方法、不新增能力名，协议 minor 版本号不动。

#### 1. 分层判据与七动作分层表

- **判据**：重复误触或在错误时刻执行后，**宿主状态不变**（仅读取名册，或仅将 App 切到前台导航）就是**只读档**（`readOnly`）；事后**能从宿主侧看到变化**（发出消息、打断正在运行的回合、新建会话、替人回答待答提问或批复审批）就是**写档**（`write`）。锁屏、Siri 语音与快捷指令自动化能以同样低的门槛触达每一个动作，因此安全边界按动作本身划分，而不是按触发入口划分。
- **缺省兜底**：`ShortcutTiers.tier(of:)` 对未在表中出现的动作一律按 `write` 处理，确保漏配时落在安全一侧。
- **分层表**（对应 `ShortcutTiers.table`，共七行）：

| `ShortcutAction` | Intent 类型 | 中文动作名 | 安全分档 | 执行前确认要求 | 宿主侧影响 |
|---|---|---|---|---|---|
| `running` | `RunningSessionsIntent` | 在跑什么 | 只读档（`readOnly`） | 免确认，直接执行 | 无：只读 `session.list` 与待答提问计数 |
| `openSession` | `OpenSessionIntent` | 打开会话 | 只读档（`readOnly`） | 免确认，直接执行 | 无：只通过 `whale://session/<id>` 把 App 切到前台 |
| `sendMessage` | `SendMessageIntent` | 发一句话 | 写档（`write`） | 经 `requestConfirmation` 确认后才执行 | 向指定会话发送一条用户消息 |
| `stopSession` | `StopSessionIntent` | 停止运行 | 写档（`write`） | 经 `requestConfirmation` 确认后才执行 | 发送 `session.interrupt` 打断正在运行的回合 |
| `createSession` | `CreateSessionIntent` | 新建会话 | 写档（`write`） | 经 `requestConfirmation` 确认后才执行 | 在宿主新建会话，并可附带发送首条消息 |
| `answerQuestion` | `AnswerQuestionIntent` | 回答待答提问 | 写档（`write`） | 经 `requestConfirmation` 确认后才执行 | 发送 `question.answer` 替用户提交提问选项 |
| `resolveApproval` | `ResolveApprovalIntent` | 批一次审批（批准/拒绝） | 写档（`write`） | 经 `requestConfirmation` 确认后才执行 | 发送 `approval.resolve` 替用户做出批准或拒绝决定 |

#### 2. 回执三态与中文文案对照

- **动机**：灵感来自参考实现 poki 的真机教训——44 次点击丢 3 次，而每次调用返回都是 `sent=true`。因此**动作发出不等于宿主生效**，宿主对单帧的返回不能充当最终回执，只有回读（read-back）才能确认状态变更。
- **内部术语与界面隔离**：三态名 `not_sent`、`unknown`、`completed`（代码中对应 `ActionReceipt` 的 `.notSent`、`.unknown`、`.completed`）**只出现在文档的内部术语与测试断言里，用户界面永不出现**。**未知结果绝不重放**。

| 内部三态术语 | 代码分支（`ActionReceipt`） | 判定条件 | 用户可见中文文案（`stopSentence(name:)`） | 是否重放 |
|---|---|---|---|---|
| `not_sent` | `.notSent(failure)` | 没连上宿主、未配对、开机后未首次解锁、或宿主当场拒绝该帧，什么都没发出 | `没有发出停止：<failure.sentence>` | 否 |
| `unknown` | `.unknown(.stillRunning)` | 停止已发出（或发送超时后进入回读），约 0.8 秒后回读 `session.list` 显示该会话 `agentRunning` 仍为 `true`（停止没有生效） | `停止没有生效：<会话名> 仍在运行。`（实况卡上同步写「停止没有生效」） | 绝不重放 |
| `unknown` | `.unknown(.unreadable)` | 停止已发出，但随后的回读读不到结果（链路断开、超时或名册中无该会话） | `停止已发出，但读不回结果，不确定 <会话名> 是否停下；没有重发。` | 绝不重放 |
| `completed` | `.completed(.confirmed)` | 停止已发出，约 0.8 秒后回读 `session.list` 确认该会话 `agentRunning` 已变为 `false` | `已停止 <会话名> 的运行。` | 否（已完成） |
| `completed` | `.completed(.nothingToDo)` | 执行前先读一次 `session.list`，该会话 `agentRunning` 本来就是 `false`，什么都不发 | `<会话名> 本来就没在运行，什么都没做。` | 否（未发送） |

#### 3. 停止的回读流程与灵动岛按钮交接

1. **执行前先读一次（前置回读）**：`StopVerifier.stop` 在发帧前先读一次 `session.list` 里目标会话的 `agentRunning`；若本来就没在跑（`before == false`），什么都不发，直接返回 `completed(.nothingToDo)`。
2. **发送 `session.interrupt`**：若前置读显示仍在跑（或前置读未拿到明确 `false`），调用 `session.interrupt`。若抛出非超时的 `ShortcutFailure` 或其它拒绝错误，返回 `not_sent`；若发送本身超时（`.timedOut`），因帧可能已送达宿主，不重发，直接进入回读。
3. **隔约 0.8 秒回读确认（延后回读）**：等待 `settle = .milliseconds(800)` 后，再读一次 `session.list` 里该会话的 `agentRunning`：
   - 变为 `false` → 返回 `completed(.confirmed)`，报成功；
   - 仍为 `true` → 返回 `unknown(.stillRunning)`，对话框与实况卡上写「停止没有生效」；
   - 读不回（`nil` 或抛错） → 返回 `unknown(.unreadable)`，明确告知未重发。
4. **灵动岛展开态「停止」按钮交接**：灵动岛展开态现在带有「停止」按钮（与锁屏实况卡共用 `SessionActivityInterrupt.target` 单主体判据：未过期、`phase == .running`、`runningCount <= 1`、`rows.count <= 1`），复用锁屏卡已有的 App Group 文件交接（`InterruptSessionIntent` 写入 `live-interrupts/<id>.json` 并拉起主 App，不在扩展里直连 socket；主 App 经 `LiveInterruptDrain` 排空后调用上述停止回读链路）。

#### 4. 未证明

- **灵动岛按钮与真机停止回读的真机证据尚未取得**：灵动岛展开态「停止」按钮的渲染与点击交接、`requestConfirmation` 在锁屏/Siri 下的真机确认弹窗、以及 `StopVerifier` 在真机链路上的 0.8 秒停止回读，均尚未取得真机运行证据，一律按**未证明**处理。
- **构建与单测不等于真机通过**：本机当前没有可用 iPhone 模拟器，`swift test` 与编译构建成功只证明纯逻辑与类型契约成立，不等于真机通过。

### 5.4 分享扩展

- "发给 Whale"：网页、文本、图片，选一个会话，作为 prompt 发出（图片走协议 §10.2 已有的附件通道）。
- 实现口径：扩展只写 App Group + `openURL` 交棒给 App，**不在扩展里放第二份传输实现**。
- **代价**：新 target；扩展内存预算紧，界面只做"选会话 + 确认"。

### 5.5 通知：本地 vs 推送，以及一个必须一起答的耦合问题

- **本地通知**：只能在 App 还活着的那几十秒里为"刚到的 L0"排一条。覆盖很薄，但不加任何依赖，也不改协议。
- **推送（APNs）**：唯一的 C 类。宿主直发是可行的——宿主机向外连 `api.push.apple.com` 即可，**不需要公网入口，也不需要新服务器**。代价：开发者账号的 `.p8` 密钥（账号动作）、`aps-environment` 授权、协议新章节（`push.register` + 能力名 + minor 递增）、桥里一个 ES256 JWT 与 HTTP/2 发送器。
- **耦合问题（必须先答，否则推送买到的是空货）**：协议 §3 与 §11.3 都写着，**只有在至少一个已配对客户端在线时，桥才会认领审批/提问**；不在线就让给下一个应答者。也就是说手机挂起、socket 断了以后，L0 根本不会流到这台手机上，推送来了也没有对象可推。**推送要救 L0，先得改认领语义**（让桥为已注册但离线的设备短暂保留认领，并把宿主侧的等待语义一起说清）。这是独立的一个决策，不是推送的实现细节。若不改，推送的真实收益只在 L1/L2：**"它跑完了""它失败了"现在就能救。**
- **隐私**：一旦推送，会话名与摘要会经过 Apple 的服务器。默认只推"某工作区 · 需要你的回答"，正文只在单独授权后才进通知。
- **备选**：`BGAppRefreshTask` 轮询。系统不保证时点，而且会撞上 Info.plist 里那条"不加后台模式"的否决——要采用必须先在新记录里改写那条注释，不许静默加。

### 5.6 其它（列在这免得重复讨论）

- **Handoff**：Mac 本来就是宿主，往手机接力"同一个会话"没有增量价值。
- **Siri 语义领域**（`@AssistantIntent(schema:)`）：只有在语义真的对得上时才认领，否则是骗系统。本机 SDK 里领域清单还没展开核实，**列为未核实**。
- **专注模式过滤、Watch 镜像**：更晚，且要先有 P0-P2 的入口做底。

## 6. 分阶段

每阶段独立可交付、独立可验收；前一阶段不绿不进下一阶段。

| 阶段 | 内容 | 新 target | 新 entitlement | 协议改动 | 关键验收 |
|---|---|---|---|---|---|
| **P0** | URL scheme + 深链（`whale://session/<id>`）、图标静态快捷方式、四个 App Intent（在跑什么 / 打开会话 / 发一句话 / 停止运行）、`AppShortcutsProvider` 短语、会话 Spotlight 索引 | 无 | 无 | 无 | 真机：锁屏喊一次「在跑什么」出结果；分享菜单与快捷指令里出现这些动作；点深链落到会话页 |
| **P1** | widget extension target 落地 + App Group 快照（`SharedSnapshot`）+ 锁屏配件 + 主屏小组件 + 控制中心控件 | 1 | App Group | 无 | 真机：装包后小组件可选可显示；断网时显示"截至 3 分钟前"而不是装作实时 |
| **P2** | Live Activity + 灵动岛（紧凑/展开/停止按钮/staleDate）+ L0 提问形态 | 同上 | 同上 | 无 | 真机：起实况卡后锁屏，90 秒后呈现为旧而不是"正在跑"；停止按钮真的中断 |
| **P3** | 分享扩展（网页/文本/图片到会话） | 1 | 同上 | 无 | 真机：Safari 分享到 Whale，落到指定会话并真的发出 |
| **P4** | 推送：本地通知，再到宿主直发 APNs | 无（宿主侧） | `aps-environment` | 新章节 `push.register`，minor +1 | 真机：手机锁屏且 App 不在进程里，仍在回合结束时收到通知 |

P0 之所以排第一：它**零 entitlement、零新 target、零协议改动**，交付的却是"系统里真的有这个 App 了"（快捷指令、Siri、Spotlight、分享菜单、图标长按）。地基与成品在这里重合得最好。

### 实施状态（2026-10-21 初版交付，2026-11-06 更新分层与停止回读）

| 阶段 | 代码 | 单测 / 构建 | 真机 |
|---|---|---|---|
| P0 | 已交付：`whale://` 五条路由、七个 App Intent（含 `ResolveApprovalIntent`；2 个只读免确认、5 个写档经 `requestConfirmation` 确认，停止带 `StopVerifier` 0.8s 名册回读与三态回执）、14 条中文 Siri 短语、Spotlight 实体、三条图标快捷方式 | 全绿 | **未证明** |
| P1 | 已交付：widget extension + App Group 快照 + 锁屏配件 + 主屏小组件 + 控制中心（只开链接） | 全绿 | **未证明** |
| P2 | 已交付：Live Activity 与灵动岛（系统计时 + `staleDate` 90s；锁屏实况卡与灵动岛展开态在单会话运行、主体唯一时均带「停止」按钮，复用 App Group 请求文件交接 + 主 App 排空与停止回读） | 全绿 | **未证明** |
| P3 | 已交付：分享扩展（URL/文本/最多 4 张图落盘 → `whale://send`） | 全绿 | **未证明** |
| P4 | 协议 §28 与桥侧 APNs 发送器已交付；iOS 侧登记与通知点击已接线。**没有 `.p8`，一次真实投递都没有** | 全绿 | **未证明** |

一条总账：**这一批没有任何真机证据。** App Group 标识符 `group.dev.dsh.Whale` 必须人工在开发者门户注册，在那之前带签名的设备构建通不过（`Provisioning profile … doesn't match … application-groups`），所有真机行为只有代码与产物二进制证据。单测从 694 tests / 93 suites 涨到 758 / 104。

## 7. 三个必须先验证的假设

1. **App Group 在本机自动签名下能不能签出来**（`group.dev.dsh.Whale`）。P1 之后的一切都压在它上面。验法：加一个空的 widget target + entitlement，`xcodebuild build` 一遍并装真机。签不出来就必须停下问用户要不要在开发者账号里手工建组，**不要绕过，也不要降级成"只在 App 内显示"**。
2. **意图在后台/锁屏真的跑得通**（系统拉起进程、读 token、`hello`、拿到名册）。验法：P0 落地后锁屏状态下从快捷指令跑一次。
3. **Live Activity 的 `staleDate` 在真机上怎么呈现**（锁屏后系统会不会提前结束、旧态长什么样）。验法：起一张卡、锁屏、等 90 秒截图。

## 8. 明确不做

- 不加后台 socket / keep-alive 来换"实时"（§5.5 备选已否）。
- 不把小组件做成"实时"（无推送时它只能显示快照时刻）。
- 不在扩展里放第二份传输实现；扩展只写 App Group 与交棒。
- 不为了凑入口伪造 Siri 领域一致性。
- 不用"应该可以"填空：没有真机证据的一律写进「未证明」。

## 9. 风险

- **自动签名可能签不出 App Group**：这是唯一能一次性挡住 P1-P3 的风险，所以放在 §7 第一条。
- **target 从 2 个变 4 个**：`project.yml` 是唯一真源（`xcodegen generate` 生成 pbxproj 并入库存），装包命令与 `make check` 的口径要跟着改，别让生成物与手改分叉。
- **隐私口径变化**：P4 会把会话名/摘要带到 Apple 的服务器，P3 会把用户从别处分享的内容带进会话。两处都要有显式口径。
- **真机只有一台且常锁屏**：验证节奏受设备可用性限制（本轮安装就卡在 `error 4016`），每阶段的真机验收要预留重试。

## 10. 未证明（本轮）

- 设备实际系统版本（锁屏，`devicectl` 只回型号）。
- 意图在后台的执行时限、被系统拉起的成功率。
- App Group 自动签名能否通过。
- 灵动岛/锁屏在真机上的旧态与结束行为。
- 灵动岛展开态「停止」按钮、写档 `requestConfirmation` 确认弹窗与真机停止回读（`StopVerifier` 0.8s 回读 `session.list`）的真机证据尚未取得；本机没有可用 iPhone 模拟器，构建与单测通过不等于真机通过。
- `AssistantSchemas` 里是否存在语义对得上的领域。
