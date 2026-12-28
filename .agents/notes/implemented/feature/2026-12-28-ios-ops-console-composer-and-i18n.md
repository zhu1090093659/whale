# Agent Note: iOS 移动运维台、输入框扩展与简体中文运行期键补全

Status: implemented

## Problem

桥 minor 23 提供了 Job 输出/停止、Schedule 九个端点、只读工作区文件、双向终端、队列、全局搜索、`@` 文件引用与文件回执，但 iOS 原先只有基础 `jobs.list`、审批/提问与简单 composer。同时本轮新增了模型选择器说明、终端交还确认、多宿主推送状态与审批撤销等大量英文界面文案，而中文本地化依赖英文运行期键查表（见 [2026-11-02 中文本地化记录](2026-11-02-chinese-localization-by-runtime-key.md)），漏键或把 `%lld` 写成 `%@` 都会静默显示英文。

## Decision

- **复用主 `BridgeClient` 单链路 + 独立轻量 Store**：iOS 运维数据层经 `OpsTransport` 走现有 `BridgeClient`，不在打开某个面板时新建第二条控制 socket。纯模型分别放 `JobOutput.swift`、`ScheduleOps.swift`、`FileBrowser.swift`、`TerminalOps.swift`、`QueueModel.swift`、`SearchModel.swift`、`ComposerReference.swift`、`ComposerReconcile.swift`、`DraftPersistence.swift`、`DiagnosticsOps.swift` 与 `AttachmentFileStage.swift`，App 侧在 `SessionToolbarSheets.swift` 和 `SettingsView.swift` 挂载；`BridgeClient` 只扩展多订阅者信号与运维请求适配，不改动既有冻结方法语义。
- **能力门控与单域降级**：`ProtocolV1.clientCapabilities` 追加 minor 23 全部能力名（含 `pushPrefsCapability` 与 `terminal.v1`），`PROTO=1`、客户端 `minor` 保持原值。Store 在能力集非空且缺能力时零 RPC；收到 `unknown-method` 或对应 `*-unavailable` 后把该域标为不可用并停止自动重试。`schedule` 在默认 web profile 未挂载属预期降级。
- **安全与写边界**：`jobs.kill` 要求有 `sessionId` 且确认后单次发送；Schedule 更新带 `expectedUpdatedAt` 并同时识别 RPC 与成功正文中的冲突码，重读后由用户显式重应用；文件只读且文本拼接校验 `version` 与连续行号；子代理文件回执在 `fileStage` 上传前先本地拒绝；终端 attach 槽位在 await 前登记，输入仅成功返回后清空本地输入框，`detach` 与 `close` 分开命名和确认。日志不记文件/终端/Job 正文。
- **中文运行期键表**：`ios/App/zh-Hans.lproj/Localizable.strings` 保留既有 1109 条原文不动，按键的 UTF-8 字节序插入 277 条新词条（总计 **1386** 条，首行注释计数同步更新）。键侧保持 Swift `LocalizedStringKey` 的不带位置编号插值形（如 `%lld`、`%@`，单个键 `"%1$lld …"` 仅用于源码显式 `NSLocalizedString` 键），中文值侧多参数用 `%1$…`/`%2$…` 调整语序且类型严格对应。英文环境继续回落源码字面量，不建 `en.lproj`。产品名、协议标识（`Cron`、`RRULE` 写法说明、`devices.revoke` 等）、错误码与 `accessibilityIdentifier` 按既有规则保留或按语境处理。
- 本决策与 Android 运维台记录 [2026-12-28-android-ops-console-jobs-schedule-files-terminal-diagnostics.md](2026-12-28-android-ops-console-jobs-schedule-files-terminal-diagnostics.md) 描述各自平台实现，共同契约见 [protocol-v1 §42](../../../../docs/protocol-v1.md)。

## Alternatives considered

- **为终端或文件面板开独立 WebSocket**：落选。多一条 socket 增加配对连接数与后台回收不确定性，且 `terminal.frame` 必须绑定 owning connection 才能既隔离又复用主链路保活；单链路加独立 Store 足够。
- **扩展共享 `DetailSheet` 枚举或在既有 `JobsSheet` 内塞全部运维页**：落选。会改动共享会话弹层与既有 Job 列表语义，冲突面大；独立 `SessionOpsTool` 入口与弹层按能力裁剪更可控。
- **把终端屏幕或文件正文写进本地持久缓存供离线浏览**：落选。终端与文件正文常含密钥或私有代码，持久化扩大泄露面；宿主重连 `snapshot` 与重读才是事实源。
- **用 `plutil`/`xcodebuild -exportLocalizations` 静态抽取后直接覆盖表**：本机 Windows 无 `plutil` 与 Xcode，且旧记录已证明 `-exportLocalizations` 会漏抽部分 SwiftUI 形式。改为按 Swift 字面量词法解析、对照源码确认 Int 插值类型，再保留原行做有序插入。

## Consequences

- 词条表已用脚本完整解析校验：1386 行键值全部匹配 `.strings` 语法、无重复键、无 BOM、键严格 UTF-8 字节序排序、新值所有 `%` 占位符类型与位置参数一一对应。git diff 仅为 277 行新增与首行计数更新。
- 本轮无 Swift 编译器：iOS 代码中少数通过普通 `String` 形参、`+` 拼接或三元分支传给 verbatim 出口的文案，即使表里有键也可能仍按设计显示英文（本记录不改未获授权的 Swift 文案签名）；iOS 新增测试（`OpsConsoleTests`、`SessionOpsCoreTests`、`ComposerOpsV23Tests`）与全部中文词条未在 macOS/Xcode 下构建或真机核验。
- 真机窄屏/大字体下终端特殊键行、Schedule 多字段表单与文件预览十六进制排版的截断风险未做像素级验收。
