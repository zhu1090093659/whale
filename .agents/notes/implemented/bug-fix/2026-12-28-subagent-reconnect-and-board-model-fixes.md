# Agent Note: 子代理加载超时、重连消息错位与看板模型三处新增缺陷的根因与修复

Status: implemented

## Problem

移动 Agent 运维台（协议 minor 23）联调期间确认了三组跨桥、看板插件与双端客户端的新增缺陷。它们都不是单一 UI 样式问题，而是身份寻址、时序窗口与异步状态事实源错位：

1. **子代理一多（或子会话被归档/嵌套）后，打开子代理对话一直转圈直至超时**：客户端传 `sessionId`，桥旧逻辑只用非归档 `session.list` 学父 id，且订阅不核对 `SessionAddress`，宿主却要求子会话用 `{kind:"subagent", parentSessionId, childSessionId}` 寻址；通用 `session/prompt` 也被宿主子代理归属围栏拒绝。
2. **主代理断线重连后消息排布错乱、已发送/未发送状态不同步**：桥在快照 `res` 写出前先放出了实时 `session.delta`，`turns` 未按 `seq` 排序去重且窗口切在回合中间时把 `turn.seq` 写成 `0`；同时宿主 `session.prompt` 在消息仅进入 agent 收件箱（`agent/inbox/spliced`）时就回 `accepted:true`，客户端收到 `accepted` 即出队 Outbox 并在重连时用快照 `turns` 覆盖本地转录，把尚未生成 `user/message` 的提示误判丢失，真回执随后到达又重复。两端同文提示只靠文本匹配也会错认领。
3. **看板模型与编辑写异常**：`dsh-task-board-remote` 原先只返回顶层 `{catalog, meta}`，而两端按 protocol-v1 §12.3 只从 `verification.catalog` 读目录，导致模型列表为空；Android 模型选择 patch 显式带 `reasoningEffort:""` 清掉已选档位；宿主 runner 在显式钉住的模型被 `selectModel` 拒绝时只 `console.warn` 后继续用默认模型发 Prompt；手机端 iOS 在 `applying` 期间直接丢弃后续写动作、两端 `.update` 不乐观投影且 Android 回滚/`catchUp` 存在同 revision 覆盖与 token 退化竞态。

## Decision

### 缺陷 1：真实血缘 + 精确地址 + 子代理端点路由

- 桥在 `session/list` 归档过滤前记录全部原始项中 `origin:"subagent"` 的父链接，成功读取列表立即更新血缘缓存；列表缺失时 `lineageOf` 先读在线 `ctx.sessions.get(id).header`、再读冷会话 `sessionPersistence.stat(id).header`（5 s 超时），且只认 `origin === 'subagent'` 的 `parentSessionId`，避免把 rewind/fork 分支误判为子代理。
- 普通 `kind:"session"` 地址被拒 `session/agent-busy` 时最多切 `subagent` 地址重试一次；`subagent/unauthorized` 时强制重查父 id 且仅在新旧不同再试一次。`#unfollowable` 沿祖先链（32 层、防环）确认已授权或宿主确认的根会话。`#ensureSubscription` 比较 `SessionAddress` 变化并重建订阅，`#drain` 每次 `await iterator.next()` 后先查未中止且仍是当前订阅再发。
- 已知或确认的子代理 `session.prompt` 路由 `subagents/prompt`（平铺 `{requestId, childSessionId, delivery, content, clientTimeZone?}`，回 `{accepted:true, messageId?}`），`session.interrupt` 路由 `subagents/interruptByUser`（`{childSessionId}`），未在血缘表中的会话遇 `session/agent-busy`/`session/not-found` 经 `#parentOf(..., true)` 确认血缘后才回退；子代理 `setModel`/`setEffort` 单次路由 `subagents/selectModelByUser`（`{request:{childSessionId, provider, model, reasoningEffort?}}`），RPC 成功且回执有效后才写 `modelEfforts`。子代理拒文件回执（`invalid-args`），这些子代理写均不盲重试（终审补充见 [终审一致性修复记录](2026-12-29-final-review-cross-platform-consistency-fixes.md)）。
- 客户端侧：Android 打开会话给基线加载设超时说明（`noteBaselineTimeout`）并把非关键控件/队列/标题并发解耦；父子会话页面严格按目标 `sessionId` 与代次隔离迟到响应。

### 缺陷 2：响应先行 + 水位过滤 + `optimisticId` 认领与收件箱对账

- 桥在 `session.snapshot` 请求在途期间按会话缓冲在线 `session.delta`（带 `eventSeq`，上限 4096 条防爆内存），在快照响应帧写出后再释放，并丢弃 `eventSeq <= lastSeq` 的持久增量；退役订阅不再发帧。`turnsOfRecords` 稳定按 `seq` 排序、`seenSeq` 去重，切片回合 `turn.seq` 取首条真实 entry `seq`，`pageTurns`/`turnsAbove` 同步去重。既有快照 `hasMore` 语义不改。
- 客户端 Outbox 跨重试/重连保持同一 `requestId`；`user-message` 优先用 `optimisticId === requestId`（桥从 `source.rpcId` 投影）认领乐观行，仅缺 `optimisticId` 时回退文本匹配。快照落地保留「已 accepted 未回声」挂起行并去重快照内已有 `rpcId`；有 `queue.v1` 时读取 `session.queue`（桥投影可选 `rpcId`，≤200 字符）与宿主收件箱**只按非空 `rpcId == requestId` 精确对账**，命中的 Outbox 项移除并迁移气泡、不重发 `session.prompt`，缺 `rpcId` 或同文本不同 `rpcId` 的项绝不按文本删除（iOS 非空 `since` 亦先落 `transcript = merged` 再持久缓存）。纯文件用户行从原始快照 entry 恢复并按 `seq`/`messageId` 去重。
- 两端异步快照/增量合并均检查选中会话 id 与请求代次/水位（Android 还在详情加载中用请求代次守卫 `queueItems` 等并发回写），不用数组下标合并。

### 缺陷 3：双位置目录、保留/清除 patch 语义、显式失败落账与串行乐观写

- `dsh-task-board-remote` 的 `board.options` 同时返回顶层 `catalog` 与 `verification.catalog`（同一对象），`meta` 只发宿主快照中实际存在的 `sessionDefaultPermission`/`cardDefaults`/`maxSubtaskDepth`。两端客户端优先读非空顶层 `catalog`、回退 `verification.catalog`；目录为 `nil/null` 视为暂不可得而不是空白名单。
- 协议允许 `model`/`reasoningEffort`/`workspaceId`/`mode` 传 `""`/`null` 清除、省略保留；只选模型时两端 patch 只带 `model: "<provider>/<model>"` 省略 `reasoningEffort`。显式钉模型的卡片遇 `selectModel` 拒绝抛 `ModelSelectionError` 终止 launch、零 Prompt 入队，经 `ledger.settle` 单次落 `failed`+`errorCode:"model-selection-failed"`+`error`（保留在账本、快照执行记录与导出投影中），客户端经 `board.changed`/快照观察。未钉模型的卡片仍允许回退默认模型。未指定 effort 时读取会话既有且目标模型支持的 effort 一并选择，避免底层省略 effort 清空既有档位。
- iOS `BoardStore` 改为 FIFO `writeQueue` 串行排空写请求（调用方各自 await 自己的结果），支持 `.update` 乐观投影与拒绝回滚。Android 回滚加实例同一性判断（`snapshot === expected`）避免覆盖并发宿主读，`catchUp()` 与 `refresh()` 共用 `refreshMutex`，且 `board.apply` 应答无 token 时保留原 `adoptedToken`。
- 规格同步追加在 [protocol-v1 §42–§44](../../../../docs/protocol-v1.md)，根因与桥侧细节同时记录在 `dsh-web` 仓根 `.agents/notes/implemented/bug-fix/2026-12-28-subagent-reconnect-and-board-model-defects.*`（反引号路径，跨仓文件不建相对链接）。本记录与 [多宿主前台池记录](../architecture/2026-12-28-multi-host-foreground-pool-and-aid-push.md) 互不重复：那条记录拥有多宿主池与推送决策，本条拥有三组缺陷的根因与失败语义。

## Alternatives considered

- **子代理打开失败时无限重试 `session/follow` 或让客户端传 `parentSessionId`**：落选。宿主只对特定寻址错误值得重试一次；盲目重试放大延迟与 RPC 负载。把 `parentSessionId` 加成客户端必填参数会破坏冻结 `session.snapshot`/`session.prompt` 形状；桥侧从宿主头与持久化头恢复血缘对老客户端零侵入。
- **重连后客户端完全清空本地乐观/Outbox 行，只信快照 `turns` 或只信本地队列**：落选。前者丢掉已进收件箱但尚未消费的 prompt，后者在宿主已消费并写入 `user/message` 时造成重复。改为按 `requestId`/`optimisticId` 认领 + `session.queue` 对账 + 保留未回声行。
- **桥给所有写方法统一加 `service-unavailable` 自动重试（含 `subagents/prompt`、`jobs.kill`）**：落选。除 `session/prompt` 外宿主这些方法没有同等 `requestId` 持久去重保证，盲重试会重复执行已提交副作用；只对 `session.prompt` 保留既有重试。
- **模型选择失败仍回退默认模型继续跑（保持任务不断）**：落选。用户显式钉模型的意图被静默违背（尤其是权限/能力敏感模型），属于错误成功；显式失败并写 `errorCode` 才可被手机与账本审计。
- **两端把 `adoptedToken` 在 `board.apply` 后一律清空/重取整表**：iOS 当前仍允许 nil token 后 `catchUp()`，Android 明确保留；把两端强行改成保留 token 而不验证增量基线会冒合并错位风险，故各按已测试实现记录，不宣称两端字节级一致。

## Consequences

- **已实际运行的验证（Windows）**：`dsh-remote-bridge` typecheck + Vitest 100 文件 / 1345 passed / 6 skipped（含 `subagent-reconnect.spec.ts`、终端与运维测试）；`dsh-task-board` typecheck + 129 文件通过 / 1449 passed / 1 skipped（新增模型钉住拒绝、档位保留与 null 清除测试）；`dsh-task-board-remote` typecheck + 5 文件 / 44 passed；Whale Android `assembleDebug` 通过，`testDebugUnitTest --rerun` 在测试 JVM 环回 hosts 覆盖（`JAVA_TOOL_OPTIONS=-Djdk.net.hosts.file=… -Djava.net.preferIPv4Stack=true`，规避本机 TUN 把 `InetAddress.getLocalHost()` 映射为 198.18.0.1 的环境干扰）下 71 套件 / 477 测试 / 0 失败全新执行通过（含 `BoardModelHotfixTest`、`SessionOpsFeatureTest` 等）；裸跑 `--rerun` 的 38 个失败全部是上述 4 个既有路由/寻址测试类的环境网络地址问题，非本轮代码回归。桥终端与看板 worker 另做过本机一次性真实 `TypertGatewayService` + `terminal-controller` 描述符冒烟（临时脚本已删未入库，不作为本仓留存文件证据）。
- **未运行/未验证**：当前环境无 Swift/Xcode，`BoardStoreTests` 新增 5 项、`ComposerOpsV23Tests` 的乐观认领/快照保留测试、`SessionOpsCoreTests` 与 `OpsConsoleTests` 均未在 macOS/iOS 编译执行；未在真实在线宿主做大量嵌套子代理与频繁重连压测，未在物理 iPhone 17 / Android 真机验证看板失败提示、队列对账与打开归档子会话全流程。
- `board.options` 返回的 `verification` 只含 `catalog`，不含旧文档示意里的 `settings`/`contract`；`board.apply` 的 `run` 模型失败是异步结果，UI 在收到 `board.changed` 或下一次快照前仍可能短暂显示 running，这是异步执行的既定表现。
