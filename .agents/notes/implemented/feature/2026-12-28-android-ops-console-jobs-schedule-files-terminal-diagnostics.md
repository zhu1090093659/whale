# Agent Note: Android 移动运维台（Job、Schedule、文件、终端与诊断）

Status: implemented

## Problem

协议 minor 23 与桥端 `jobs.output`/`jobs.kill`、`schedule/*`、`files.*`、`host.readiness`、`devices.*`、`diagnostics.link`、`plugins.list` 及 `terminal.v1` 双向流已经就绪，但 Android 端只有基础 `jobs.list` 弹层和常量，缺少完整的游标续读与停止、调度 CRUD/暂停恢复/立即执行/历史/CAS 冲突处理、只读文件目录与预览、交互终端全双工与快照恢复、诊断/插件/就绪度/设备吊销入口。同时必须满足：宿主是事实源、旧宿主优雅降级、写操作绝不盲重试、终端输入绝不重放、高容量帧不挤垮审批事件、敏感正文不进 `EventLog` 且不持久化到本地缓存。

## Decision

- **单一 WebSocket 上的独立 `ops/` Store 层**：在 `android/app/src/main/java/dev/dsh/whale/ops/` 定义 `OpsTransport` 接口与 `BridgeClientOpsTransport` 适配器，全部复用现有 `BridgeClient` 的 `requestElement`（`terminal.list`/`shells`/`handBack` 返回数组或字符串而非对象）与 `hostCapabilities`/`link`/`signals`，不另开 WebSocket。`ProtocolV1.clientCapabilities` 追加 `host.ops.v1`、`jobs.output.v1`、`jobs.kill.v1`、`schedule.v1`、`files.read.v1`、`diagnostics.v1`、`terminal.v1`（`PROTO` 仍为 1，`/ios/v1` 不变），因为桥端对未在 `hello.cap` 声明的能力直接回 `unknown-method`。
- **能力门控与旧宿主降级**：各 Store 先做能力预检（已知非空能力集缺少对应能力时零 RPC），运行期收到 `unknown-method` 或域不可用错误码（`schedule-unavailable`、`jobs-unavailable`、`files-unavailable`、`terminal-unavailable`、`host-ops-unavailable`、`diagnostics-unavailable`、`plugins-unavailable`）时把该域标为 `OpsAvailability.Unavailable` 并停止后续请求；其余域互不影响（例如只有 `host.ops.v1` 时设备与就绪度仍可用，插件/链路诊断显示不可用卡）。UI 菜单 `availableSessionOpsTools` 严格按 `effectiveCapabilities`（已扣除 withdrawn 能力）过滤入口。
- **Job 游标与单次 kill**：`JobOutputBuffer` 按 UTF-8 字节偏移拼接 `chunks`，重叠区间只追加游标之后的字节（跨多字节字符切口跳到下一个完整字符），维护单调 `nextCursor`/`eof`/`lossy`/`gapDetected` 与有界字符尾窗。跟随模式在 `eof` 时自动停止并受 `jobs.changed` 事件驱动更新行状态。`jobs.kill` 单次调用、绝不自动重试，失败提示用户核对状态后再手动决定；无 `sessionId` 的 unowned job 不发送 kill。
- **Schedule 全量操作与 CAS**：`ScheduleTimingInput`/`ScheduleTargetInput` 严格镜像宿主 snake_case 输入 schema（`after_seconds`/`every_seconds`/`time_zone`/`daily`/`weekly`/`cron`/`rrule`）与 camelCase 记录回放（`fromRecord`）。更新/暂停恢复/删除均带 `expectedUpdatedAt`；冲突既解析桥返回的业务码 `schedule_conflict`（正文 `code` 字段）也兼容 RPC 错误码。冲突发生后立即用 `schedule.view` 拉取宿主最新条目供对照，只有用户显式点击「Reapply mine」才基于新 `updatedAt` 重新提交一次。`schedule/deleteInactive` 与 `schedule/deliveryLimits` 严格发空载荷 `{}`（桥端非空载荷直接拒绝）。`schedule.changed` 经 250 ms 防抖触发静默刷新，断线重连恢复 Live 后自动静默刷新。历史记录按 `nextBefore`/`before` 游标分页并按 `messageId` 去重，处理游标失效与宿主保留裁剪提示。
- **只读文件浏览器**：所有请求强制 `workspaceFileScopeId = sessionId`（绝不回退到其他字段）。请求 `location.path` 使用绝对路径；响应里的 `listing.path`（相对授权根）只作展示元数据，子项跳转用当前请求的绝对路径拼接 `entry.name`。文本预览按 1-based 行窗口拼接，`WorkspaceTextBuffer` 校验 `version` 与连续行号（版本变化或跳号即拒绝继续拼接并提示重载）；`workspace-file/not-text` 自动回退 `files.readBytes` 并生成十六进制 hex 预览（有界字节与字符上限）。全链路只调用只读方法（含 `files.stat`/`list`/`read`/`readBytes`/`search` 与 `session.list`）。
- **交互终端全双工与快照恢复**：
  - 纯 Kotlin `AnsiScreenBuffer` 解释 `snapshot.screen`（ANSI 序列化串）与后续 `output.data` 的同一字符网格状态，支持跨帧拆开的 CSI/OSC 序列、`sequence <= lastSequence` 去重、光标移动/擦除/滚动与 resize；不引入第三方终端模拟依赖。
  - 附件槽位在 `terminal.attach` RPC await **之前**登记并生成代次号，因为桥端泵在 attach 响应返回前就可能发来 `snapshot`；过期代次的帧或迟到的 attach 响应直接丢弃。`end` 帧保留最后一屏并禁止再发输入。
  - `detach` 只调用 `terminal.detach` 并清理本机附件输入态，宿主 shell 存活；`close` 才调用 `terminal.close` 杀进程。断链时本地标记未连接并清空 client sequence；恢复 Live 后重新 `attach` 拿全新 `snapshot` 恢复屏幕。客户端没有重放队列：限流/溢出/超时/断连时输入一次都不重发，UI 输入框只在 `sendInput` 返回成功后才清空。
- **高容量隔离与敏感保密**：每个 Store 各自收集 `transport.signals`（复用桥客户端每订阅者有界 `SignalPriorityBus`），终端帧只做纯内存同步解析，不阻塞控制面队列；审批/提问等关键事件优先级不受 5000 帧级 `terminal.frame` 洪峰影响（已有纯 JVM 测试验证溢出转 Gap 且不挤掉关键事件）。终端输入 `data`、屏幕 `screen`、输出 `data`、文件正文、Job 输出正文均不写 `EventLog`（`EventLog` 已有整类方法/主题帧正文抑制，测试加锁），也不写入 Room 或 SharedPreferences；调度 prompt 仅在内存 StateFlow 与界面短暂展示。桥日志仅包含稳定错误码与计数。
- **入口与降级 UI**：
  - 会话内：新增 `ui/session/SessionToolbarSheets.kt`（`SessionOpsTool`/`SessionOpsToolbarMenuItems`/`SessionOpsToolbarSheets`），在 `SessionDetailScreen.kt` 仅做三处小插入（独立 `activeSessionOps` 状态、溢出菜单项、`when (activeSheet)` 后的弹层挂载），不碰 `DetailSheet` 枚举与既有 `JobsSheet`、审批、`@`、Board、名册代码。
  - 宿主级：在 `ui/settings/SettingsHome.kt` 增加「Agent operations」分组与内部状态 `opsDestination`，由 `ui/settings/SettingsOpsEntry.kt` 承载完整页面（Jobs、Schedule、Files、Terminals、Diagnostics/Devices/Plugins）。`Files` 和 `Jobs`/`Terminals` 支持从 `session.list` 选择会话 scope 并自动使用会话 `cwd` 打开文件根。
  - 终端页区分「Detach (keep shell)」与「Kill process」（后者弹确认框），支持特殊按键行（Enter `\r`、Tab、Esc、Ctrl+C/D、方向键）、read-only / `ack.refusal` 禁用输入与 resize。诊断页分 Overview（`diagnostics.link` + `host.readiness` 域表）、Devices（吊销确认、当前手机自我吊销后提示重新配对）、Plugins（Loader 条目 fiberPhase/diagnostic 与 preset 组成）三个标签。

## Alternatives considered

- **把运维方法并入 `SessionStore` 或新建第二个 `BridgeClient` 连接：** 前者已经过大且由其他并行任务修改，易冲突；后者会重复拨号并引入第二条 writer lease 与能力状态。选择挂在共享 `BridgeClient` 上的独立 `ops/` Store，各自有界订阅事件。
- **给 `DetailSheet` 枚举加值或改旧 `JobsSheet`：** 会改动共享 `SessionSheets.kt`（写范围外）并扩大与并行会话核心任务的冲突面；在 `SessionToolbarSheets.kt` 内独立枚举和弹层只需 3 行挂载。
- **给 `SettingsPage` 枚举加新值：** `WhaleAppRoot.kt`（写范围外）只对 `HOME`/`CONNECTION` 分支渲染，`isAccount=false` 的新枚举值会落入空白界面；因此用 `SettingsHome` 内部导航状态加独立 `BackHandler` 处理返回。
- **重连后自动重发未确认输入队列：** 断链重连时无法确定字节是否已被 PTY 消费，自动重放会造成命令重复执行；改为明确提示未发送、由用户手动决定，并用宿主新 `snapshot` 作为唯一屏幕事实源。
- **把终端屏幕或文件正文缓存进 Room：** 便于离线查看但会把敏感正文持久化到磁盘并需要升级数据库 schema；运维域以实时宿主为事实源，正文只驻留内存，Job 列表与草稿等既有缓存继续由现有 `SessionStore`/`SessionCache` 负责。

## Consequences

- 新增 JVM 测试位于 `android/app/src/test/java/dev/dsh/whale/ops/`，覆盖线缆常量与 `hello.cap`、EventLog 脱敏、`SignalPriorityBuffer` 洪峰有界性、Job 字节游标重叠/UTF-8 切口与单次 kill、Schedule CRUD/空载荷/CAS 正文冲突与冲突重放/历史分页/防抖与旧宿主降级、文件 `workspaceFileScopeId`/只读断言/分页版本与二进制回退、终端 attach 前 snapshot 竞态/去重/ack/end/detach 与 close 区分/断线恢复零重放、诊断插件部分降级与自我/他人吊销。
- 本变更未验证物理真机与真实运行宿主（无交互式终端 PTY 真机联调证据），Compose 界面仅通过编译与模型/Store 单测，UI 像素与横竖屏/窄屏表现待真机验收。
- 桥端对未列入 `BridgeClient.READ_ONLY_METHODS` 的 `schedule.list`、`terminal.list` 等按业务写管理 writer lease 门控（配对主链路 writer active 时正常）；这保证只读请求也不会在非 writer 备链上乱序发出，但重连切换瞬间可能以 `not-sent`/`disconnected` 失败，Store 已将其作为普通可重试读取错误呈现。