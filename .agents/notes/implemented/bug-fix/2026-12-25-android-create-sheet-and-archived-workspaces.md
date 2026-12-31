# Agent Note: 新建会话顶部选择与归档后工作区可选修复

Status: implemented

工作区清单成功返回后的目录来源与记忆更新由[历史工作区过滤规则](2026-12-31-mobile-deleted-workspace-roster.md)取代。

## Problem

用户反馈两点：一是创建会话页把所有工作区、自定义路径和所有预设说明平铺在一条长滚动列表里，选项多时「创建」按钮被推到屏幕外，选中态与「跟随宿主默认」也容易混淆；二是某个工作区的会话全部归档后，在创建对话里无法选中该工作区。

归档丢工作区的根因来自三层叠加：

1. 协议 §16 规定 `session.list` 直接省略已归档会话（行里恒为未归档），所以 `state.sessions` 天然不含只剩归档会话的目录。
2. 原 `createChoices` 在 `workspace.list` 非空时完全丢弃会话 `cwd` 兜底目录；而在 `workspace.list` 尚未加载、加载失败或宿主未提供注册表时，只从 `state.sessions` 提取目录——归档一清空，`cwd` 就消失。同时 `SessionStore.loadWorkspaces()` 一旦拿到非 null 快照（包括空的 `WorkspaceList`）就永久命中缓存不再请求，`refreshWorkspaces()` 又会先把 `workspaces` 置 null 再拉取，刷新失败连旧列表都丢掉。
3. 若宿主上的工作区记录被删或客户端持有陈旧 `workspaceId`，原 `session.create` 遇到 `workspace/not-found` 直接报错，不会回退到该工作区的目录创建。

## Decision

- **UI 结构（参考 DSHGO 顶部选项方式，用 Whale 组件与色彩语言实现）**：`NewSessionSheet` 改为固定高度弹层 + 固定底部「创建」按钮，中间内容可滚动。主页顶部只放两张摘要选择卡：「工作区」（图标、标题、等宽路径、`已关联`/`目录` 徽标）与「预设模式」（当前生效预设标题、描述、`默认` 徽标），下方紧跟一行轻量 `FilterPill` 快速切换预设。点击卡片进入同一弹层内的单选页（`ChoiceRow` 单选圈、工作区超过 5 个时出现搜索框、底部保留自定义绝对路径输入、右上角手动刷新），点选后回到主页。系统返回键在子选择页先返回主页。上次成功创建的工作区与预设用本地 SharedPreferences 记忆。
- **所有来源合并而非二选一**：`createChoices(workspaces, sessions, knownWorkspaces, registryLoaded)` 先放全部当前注册工作区（即使零活跃会话），再合并持久化已知路径，最后并入 `state.sessions` 的最近目录，按规范化路径去重。当前注册表非空时仍保留未注册的 `cwd` 目录选项。
- **已知路径持久化**：`SessionStore` 在成功 `workspace.list`、名册 hydrate 与每次 `session.list` 更新时，把见过的 `{id, path, title}` 合并写入既有 `KeyValueStore`（`kv` 键 `WhaleKnownWorkspaces.v1`，上限 120 条）并放进 `SessionState.knownWorkspaces`。即使之后所有会话归档、或重启 App，`createChoices` 仍有该目录。若宿主本次已明确给出注册表（`registryLoaded = true`）而某已知路径不在注册表内，则以 `cwd` 方式创建；注册表暂不可读时保留已知 `workspaceId` 以保留挂接关系。
- **刷新不毁缓存**：`loadWorkspaces(force)` 与 `loadAgentPresets(force)` 用 `Mutex` 合并并发请求；`loadWorkspaces()` 保持原有一次性缓存语义以兼容既有调用，`NewSessionSheet` 打开时调用 `refreshWorkspaces()` / `refreshAgentPresets()` 强制拉新。拉取失败只记录 `workspaceFailure`/`agentPresetFailure`，不清空旧的 `workspaces`/`agentPresets`。
- **失效 `workspaceId` 自动回退 `cwd`**：`SessionStore.createSession` 在收到 `workspace/not-found` 且已知目标路径时，自动去掉 `workspaceId` 改用 `cwd` 重发一次 `session.create`；其他错误原样返回。选择工作区创建时 UI 同时传 `workspaceId` 和 `path`（`createRequest` 首次请求仍只发 `workspaceId`，既有载荷契约不变）。

## Alternatives considered

- **把归档会话重新塞进 `session.list`：** 违反冻结协议 §16「名册不再携带已归档会话」的字节优化约定，也会改变其他客户端语义，明确不做。
- **只靠 `archivedSessionIds` 反推工作区：** `workspace.list` 的 `archivedSessionIds` 只有会话 id 没有目录路径，在会话行已被 §16 省略时无法还原目录，因此必须持久化曾经见过的路径。
- **在选工作区时直接展开内嵌大列表或只保留横向胶囊：** 工作区多时既占高度又难搜；摘要卡 + 独立单选页更接近用户点名的 DSHGO 交互，也能复用 Whale 现有 `SectionCard`/`ChoiceRow` 视觉。
- **像 DSHGO 那样不立即建会话、等首条消息发出才创建：** 会改动 Whale 既有「先建空会话再进入会话页」的路由与测试契约，本次保持显式点击「创建」即建会话的交互，只修入口与布局。

## Consequences

- 某工作区会话全部归档后，只要它仍在宿主注册表、或曾被本机记录过路径，创建页就能选中它；宿主已删除该工作区记录时自动退回目录创建。
- 打开创建弹层每次都会发一次 `workspace.list` 与 `presets.list`（互斥锁去重并发），换来桌面端新增工作区及时可见。
- 既有 2 参数 `createChoices` 单测的预期从「注册表非空时只返回注册表项」更新为「合并未注册会话目录」，这是有意的行为修正。
- **未证明：** 本机无 Android 物理设备或模拟器连接，交互已用 Robolectric 截图测试（含选中无活跃会话工作区后回主页的截图）验证视觉与流程，未在真机宿主上实测。
