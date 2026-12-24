# Agent Note: 在手机端落一套看板协议核心

Status: implemented

## Problem

[protocol-v1 §12](../../../../docs/protocol-v1.md) 追加了 `board.v1`：三个方法（`board.snapshot` / `board.options` / `board.apply`）、一个只带 `revision` 的主题 `board.changed`，以及一个能力名。规格冻结了线路，但手机端此前没有任何一条代码路径能读看板、读目录或写回一套 action。UI 若各自解释宿主形状，同一张卡会在两处读出两种样子，而且每次加字段都要再解释一遍。

三件事决定了这次必须自己做，而不能只包一层转发：

- **拒绝语义归宿主**（§12.3）。客户端不得另立判定，否则同一张卡会在桥和手机上得到两种"能不能"。
- **`revision` 只做落后检测**，不是乐观锁（§12.5）。宿主不会因为版本落后拒写，冲突是最后写入胜。
- **权限确认是人在浏览器里按的动作**。`task_board_run` 与宿主的确认门都明说这一点；手机没法替人按，所以高于会话默认的权限在手机上只能是不可选。

另外三处宿主行为正文没写，是读 `dsh-task-board` 源码时才发现的，直接决定了实现：

- `apply()` 的回包是"ledger 状态 + revision"，**不含** `sessionDefaultPermission` / `maxSubtaskDepth` / `teamRunAvailable` / `goalRunEnabled` / `cardDefaults`（`host-service.ts` 的 `applyBoardAction`）。整包替换会静默丢掉权限上限。
- 快照的 `tasks` **包含**已归档（`archivedAt`）与隐藏（`hidden`）的卡，过滤是客户端的活。
- 模型目录在 `board.options.verification.catalog` 里，且 §12.6 要求每次进设置区重取，不能按会话缓存。

## Decision

- **新增 5 个 RemoteKit 文件**：`BoardModels.swift`（快照/卡/列/标签/排程/执行/验收 + 分组筛选 + options）、`BoardSchedule.swift`（排程写入侧：星期、三档预设、patch 与 create 规则）、`BoardAction.swift`（action 编码与 requestId）、`BoardRules.swift`（权限守卫与目录选项）、`BoardStore.swift`（`@Observable` 状态机 + `BoardTransport` 协议 + `BridgeClient` 实现）。
- **字段名逐字对齐宿主**（`core/tasks.ts` 的 `TaskRecord`、`protocol.ts` 的 `TaskBoardSnapshot`/`TaskBoardAction`/`TaskBoardVerificationOptions`）。`status`、`permission`、`schedule.mode`、`verification.applicability` 保留线上原文串：认识的才映射成枚举，不认识的不许把整张卡读坏。时间戳一律 `Int?`，整数保持精确（沿用 `JSONValue` 习惯）。
- **没有 `revision` 的快照一律不采纳**：它无法参与落后检测，收下就只是一份不知道新旧的缓存。
- **Action 面是"手机真能完成的动作"全集**：create / update / move / archive / restore / delete / settle / run / rerun / record-external-outcome / reset-verification，加 `set-schedule`。注意 `set-schedule` 是**动作 kind**（宿主 `TaskBoardAction` 联合里的一个成员），不是方法：§12.3 的方法只有 `board.snapshot` / `board.options` / `board.apply` 三个，排程开关作为一个 action 走 `board.apply`。
  `run` 与 `rerun` 是宿主同一条路径上的一个布尔：两者都在有 open execution 时被拒（`host-ledger.ts` 的 "task is already running or missing"），`rerun` 额外把根卡重置回 `todo` 再开跑。哪一档由卡片状态决定，**客户端不替 UI 选，也不做本地守卫**（本地猜一个等于造第二个判定）。
  `confirm-permission` / `set-parent` / `rename-tag` / `delete-tag` / `extension-action` / `import` 不提供。`confirm-permission` 是有意不做而不是漏了：高于会话默认的权限绑定由人在 board UI 里确认，手机发它等于替人担保一次提权。
  create 的卡 id 由客户端铸造（宿主要求调用方命名），`requestId` 在 `BoardCommand` 构造时生成，重试复用同一个命令实例、新意图换新键。
- **权限守卫按宿主的 `TASK_PERMISSIONS` 阶梯判**：高于会话默认的项 `isSelectable == false` 并带一行理由（要在浏览器里确认）；会话默认未知或陌生时**不设上限**——凭空设一个上限会把真正可选的项藏掉，而写出去的判定仍是宿主的。
- **排程只做"看 + 开关 + 三档预设"**：每天 / 每周 / 一次性换算成宿主的 5 字段 cron（`<分> <时> * * <周>`，周日为 0）或 `mode: "once" + at`。不做自由 cron 文本解析：手机屏幕校对不了 5 个字段，宿主也只在往返之后才拒。时区默认省略（跟宿主进程时钟），一次性规则丢掉 `maxRuns`（宿主对它隐含预算为 1）。
- **模型与推理强度只来自 `board.options.verification.catalog`**：`BoardRules.modelOptions` 把目录拍平成带 provider 的选项，effort 从该模型的 `reasoning.efforts` 取；目录里查不到的路线返回 nil，UI 因此能把"这张卡的 pin 不在本机目录里"画出来，而不是让手打。
- **Store 的同步规则**：`load` 只读快照，`loadOptions` 单独读目录（§12.6）；`board.changed` 只在事件 revision **领先**本地时重取，读回之后如果事件里的 revision 仍更新就再补一次读（读到不前进即停）；采纳是单调的，旧 revision 不覆盖新 revision；`apply` 的乐观投影只改内容不改 revision，失败回滚只在"当前快照仍是那一版"时执行，`apply` 回包与旧快照 merge 以保留部署字段。
- **快照解析离开 main actor**（`Task.detached`）：全量快照是这份协议里唯一能合法撞到 10 MiB 上限的帧。
- **`SessionStore` 增加 `attachBoard` 转发 `board.changed`**：一条连接只有一条事件流且 `BridgeClient.signals()` 是单消费者，SessionStore 已经占着它，看板没有第二条入口。
- **`hello` 声明 `board.v1`**。既有两条逐字断言 `cap` 数组的测试随之更新——这是有意的线路变更，不是回归。

## Alternatives considered

- **复用 `ComposerWire` 的 `ModelCatalog.parse` 直接读目录**。形状不同：`session.models` 有 `current`/`failures`，`board.options` 有 `default`/`groups`，复用得先伪造一个 `current`。只复用了更内层的 `ModelChoice` / `ModelProviderGroup` / `ModelReasoning`。落选。
- **用 `Codable` 解码整棵快照**。宿主的卡是会加字段的（§12.3 明说不解释 `tasks`），`Codable` 的严格解码会让一个新增字段废掉整帧；而 `JSONValue` 还保住了整数精度。落选。
- **让手机解析自由 cron 表达式**。手机上没法校对，宿主也只在往返后拒；把校验留在生成侧（预设）就够。落选。
- **把高于会话默认的权限也画成可选**，让用户点了再由宿主拒。确认门是人在 board UI 的动作，bridge 不能替，点了只会得到一次拒绝并把状态弄乱。落选。
- **BoardStore 自己订阅 `BridgeClient` 的信号**。`signals()` 单消费者，第二次调用会顶掉 SessionStore 的那一条，转录立刻失效。落选。
- **乐观更新时把 revision 自增**。`revision` 是宿主 ledger 的事实，自增会压掉证明写入落地的重取（也违背 §12.5 的"只用于落后检测"）。落选。
- **`apply` 的回包直接替换快照**。宿主的 `apply()` 不返回部署字段，替换会把权限上限清空，UI 会立刻允许越权选项。落选。
- **在手机上实现 create 的 `status` / `hidden`**。宿主的 create 门是 `exactKeys` 白名单，不接受这两个键，发出去只会 `invalid-args`。落选。
- **不在手机上提供 `run` / `rerun`，看板只读不跑**（本记录的第一版）。被复核否掉，理由成立：开跑就是看板上最要紧的按钮，少了它这一层等于交付了一个不能用的看板；而宿主对这两个动作的拒绝语义本来就完整（open execution、归档、未确认的提权绑定），客户端不需要补任何判定。改为提供，但**不替 UI 选档**。落选。

## Consequences

- 公开契约稳定在五个类型族上：`BoardSnapshot`（含 `BoardTask` / `BoardColumn` / `BoardTag` / `BoardSchedule` / `BoardExecution` / `BoardVerification`）、`BoardOptions`（含验收块与 `BoardModelCatalog`）、`BoardAction` / `BoardCommand` / `BoardNewTaskInput` / `BoardTaskPatch` / `BoardSchedulePreset`、`BoardRules`（配 `BoardPermissionChoice` / `BoardModelOption` / `BoardEffortOption`）、`BoardStore`（`load` / `loadOptions` / `apply` / `noteEvent` + `groups` / `query` / `permissionChoices` / `modelOptions`）。`BoardTransport` 是给测试与预览的缝，`BridgeClient` 已实现它。
- 手机不做的：权限确认（提权只归桌面）、父子挂接、标签改名/删除、扩展动作、导入。`run` / `rerun` 提供但只发动作：会话开在手机上不一定看得见，所以卡片状态由 `board.changed` 触发的重取来说明，客户端不伪装出"进行中"的本地执行记录。
- 预设只有"写"的方向：不识别一张卡上已有的 cron 表达式属于哪一档，设置区显示原文。要看懂任意表达式就得写一个 mini 解析器，而这一版明确不做。
- 转发 `board.changed` 的那三行只有编译级验证：构造一个 `SessionStore` 需要真 socket，单测里没有这个替身。`BoardStore.noteEvent` 本身是单测覆盖的。
- 验证：`cd Remote && xcrun swift test` → 276 tests / 36 suites 绿（既有 220 条无回归）；`make structure` 通过。真宿主 → 真手机的往返仍未接（`board.v1` 的插件在本次工作区里没有检出，按 §12 的正文与 `dsh-task-board` 的宿主形状实现）。
