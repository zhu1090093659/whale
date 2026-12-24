# Agent Note: 手机端输入框补齐到桌面水平（协议 v1 §10）

Status: implemented

## Problem

三件事在真机上都成立：

- 订阅中的会话看不到**别人在桌面发的提示词**——桥的增量只有 5 种，没有用户消息这一条。
- 手机输入框只能打纯文本：没有附件、没有权限模式、没有模型与思考档位。桌面上这些都是常驻控件。
- 因此手机在"换个模型再问"或"把这张图发过去"这类最日常的动作上必须换到电脑。

协议面的事实（都不是猜的）：`session.prompt` 的载荷原本只有 `{sessionId, text, requestId}`；harness 本身**已经**定义了 image content part 与只读的 `session/attachment`；权限与模型都是会话级持久状态，且都有自己的投影；帧上限 10 MiB。

## Decision

- **契约先冻结再施工**：[protocol-v1.md](../../../../docs/protocol-v1.md) §10 由派发者写成唯一权威，宿主与客户端两个实现者并行照它做，谁发现不符就报告而不是改协议。事后把实现暴露的 4 处不符回写进 §10（`bytes` 而非 `byteSize`、冷会话拒绝、`options` 只过滤 `custom`、响应刻意不含 `routableProviders`）。
- **附件不自建 id 生命周期**：`session.prompt` 多一个 `attachments` 键，桥把它转成 harness 原生的 image part；缩略图靠只读的 `session.attachment` 取回。上限取每个附件 **base64 文本 ≤ 6 MiB**（比 harness 的 20 MiB/图更紧，因为要在一帧 10 MiB 里塞下）。
- **权限走 host 进程内服务**：网关的 26 个远程方法里**没有** permission/approval setter，而桥本身就是 cordis 插件，所以直接调 `ctx.permissionPresets.set(session, id)`。它的语义就是桌面的 `/permission <preset>`，append 同一批事件，桌面 GUI 读同一投影因而自动同步——**桌面一行没改**。
- **权限选择器与单次审批分开**：`session.setPermission` 改会话级持久模式；`approval.request`/`approval.resolve` 仍是单次工具审批。两者不互相替代，也不混进同一个 UI。
- **模型档位作为模型的二级选择**，不占第三个 chip：手机上三个 chip 必然挤出省略号。
- **状态行给 token 数，不给百分比**：协议没有上下文窗口尺寸字段，出百分比就要编分母。
- **客户端补 `messageId` 账本**：§10.1 原以为去重规则已存在，实际上 `appendUserMessage` 只挡空文本。账本同时抑制宿主回显的手机自己那条，否则每次发送多一行。
- **冷会话明确拒绝**：`current`/`set` 要活的 `Session` 对象，而名册会列冷会话。这种情况回 harness 码 `session/not-found`，不拿默认值冒充。

## Alternatives considered

- **自建分片上传协议**（`attachment.begin/chunk/finish` → `attachmentId`）：能支持 >6 MiB 与断点续传，但要在 harness 已有的持久化之上再造一套 id 与生命周期，协议面也大一圈。一帧装一张 2K 图（base64 后约 4 MB）足够，故否。
- **权限只做只读展示**（列出当前模式，不让切）：实现成本最低，但不满足"补到桌面水平"，用户明确要求切换后 chip 立刻反映，故否。
- **给权限与模型各加一个能力开关（`hello.cap`）**：`trim`/`page` 用开关是因为它们**改变既有响应**；新增 delta kind 与新增方法对老客户端天然安全（`DeltaKind` 是字符串常量、未知 kind 落到 `.unhandled`），没有开关的必要，故否。
- **放行 `auto` 进选项 vs 字面排除**：`auto` 在被 catalog 广播时确实可设置，排除它会造出"当前是 auto 却选不回来"，故按"只过滤 `custom`"实现。
- **在 320pt 真机上验收**：iOS 27 已无 320pt 设备（SE 1st gen 是 `Incompatible device`），改为把 composer 钉在 320pt 容器里截图，并如实标注。

## Consequences

- 宿主侧 `tests/composer.spec.ts` 26 用例 + 该包既有回归 = **205 passed**；客户端 `RemoteKit` **190 tests / 28 suites passed**；两侧构建与类型检查通过。
- **桌面 ↔ 手机的往返没有跑过**：用户裁定不动当前宿主进程，端到端改为用户自跑，交付 验收清单（`docs/evidence/2026-10-17-composer-parity-acceptance.md`） 与自带配对流程的驱动脚本 `scripts/composer-parity-e2e.mjs`。这是本卡最大的一条未闭合证据，不得在报告里写成"已通过"。
- 冷会话读不到也切不了权限；这是实现的能力边界，不是 bug。
- 真机选择器（Photos / 文件 / 相机）没有被自动化驱动过；模拟器构建用 `CODE_SIGNING_ALLOWED=NO`，Keychain 配对路径未在本轮验证。
- 客户端改动落在独立 worktree 里，主检出的未提交改动未被触碰。

- 交互层由 `Remote/UITests/ComposerUITests.swift` 用真实点选覆盖（5 用例全绿）；真机选图与超限拒绝仍是未闭合项。
