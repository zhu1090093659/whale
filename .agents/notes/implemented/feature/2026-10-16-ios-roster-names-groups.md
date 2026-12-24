# Agent Note: 名册显示真名字、按工作区分组、三组可见选项

Status: implemented

## Problem

名册行只有 id 可用：`session.list` 的 `title` 恒为 `""`（[protocol-v1.md](../../../../docs/protocol-v1.md) §2），
827 个会话既分不出工作区，也认不出哪一个在做什么。host 侧本轮把协议往前推了一格：行里多了可选键
`cwd` / `parentSessionId` / `origin` / `blank` / `archived`，并新增只读方法 `session.titles`（一批最多 100 个 id）。
老 host 一个键都不发，且本机实测对 `session.titles` 回 `unknown-method`——扩展必须能在这种 host 上优雅降级。

## Decision

**1. 读法是一条纯函数，视图只持有选择。** 新的 `Remote/Sources/RemoteKit/Roster.swift` 把搜索、三个隐藏开关、
排序、分组收成 `Roster.sections(_:query:)`，输入 `RosterQuery`（含 `names` 名字缓存），输出 `[RosterSection]`。
`SessionListView` 不再有任何名册规则，只把 @State 装进 query、把结果画出来。这样"隐藏空会话 + 按工作区 + 手动序
里没有的按最近更新追加"是可断言的，而不是一张截图。

**2. 缺省是未知，不是 false。** 五个新键在 `RemoteSession` 上都是可选（`Bool?` / `String?`），
`blank == true` / `archived == true` / `isSubagent`（`origin == "subagent"` 或存在 `parentSessionId`）
才构成"该隐藏"的证据。空串不是路径也不是 id。过滤器因此只能隐藏 host 明确标注过的行；对着老 host 一个开关都不减行。

**3. 名字按可见范围分页取，失败静默。** `SessionTitles.nextBatch` / `frontier` 是纯函数：先取当前显示顺序的前沿
（50 个 id），滚到已命名区域边缘（10 行内）再取下一批；**已请求的 id 在发请求之前就记账**，所以滚动、失败、重排
都不会重复请求，也不会无限重试。`SessionStore.titles` 只存非空名字——id 永远不会被当成标题缓存，
"还没取名"与"没有名字"对视图是同一个状态。请求失败只写一行 `WARN`：不弹 banner、不清名册、不阻塞列表。

**4. 三个选项用系统的 Menu 形态，状态必须看得见。** 右上角一个 `slider.horizontal.3` 的 `Menu`（44pt 命中区、
无障碍名 `Roster options`、`accessibilityValue` 用文字报当前分组/排序/过滤）。分组与排序用 `Picker`，
过滤用 `Toggle`；iOS 27 在 Menu 里把 Picker 一律内联渲染并给选中项打勾。
此外，只要 scope 不是默认值，计数行下面多一行 L3 状态摘要（"By workspace, Manual order, hiding blank sessions"），
让"为什么名册短了"不打开菜单也能答。

**5. 手动序持久化在 `WhaleManualRosterOrder`**（一行一个 id）。拖拽编辑的是**整条**序列：
`Roster.spliced` 把被过滤掉的行留在原位，只有屏幕上那些行按新顺序回插。手动序里没有的会话按最近更新追加。

**6. 同名工作区要能分辨。** 分组键是**完整 cwd**（`/x/alpha` 与 `/y/alpha` 是两个组），标题用最后一段路径；
当且仅当两个组的最后一段重名时，这两个组用父目录限定（`x/alpha` / `y/alpha`）。

## Alternatives considered

- **分组/排序做二级子菜单**（"Group ▸ Single list"，闭合菜单即可见当前值）：iOS 27 的 `Menu` 里
  `Picker` 无论用哪种 `pickerStyle` 都内联渲染，`Section("Group")` 这类标题也被吞掉。实测后放弃子菜单，
  改用勾选 + 计数行下的状态摘要行表达状态。
- **给 Picker 手写勾选行**（`Section` + 带勾选图标的 Button）：系统菜单项把勾选画在预留的前导槽里，
  手写的图标会把选项文本推离其它菜单项的文本轨道（A1）。取舍是让系统画。
- **控制行放进 section header**（保持上一轮的形态，计数与 chip 钉在顶部）：底部钉住的 header 是本列表里
  唯一可能被顶部玻璃状态条压住的元素。改成本列表的第一行，滚动即让位，风险归零。
- **沿用 `id` 前 18 字符当标签**：真名可能很长，id 的判别信息在尾部。改为全 id + `.truncationMode(.middle)`，
  有名字时用名字（`.headline`、尾截断）。
- **把名字写回 `RemoteSession.title`**：那会让"行自带标题"与"名册缓存"两个来源打架，且 id 有被当作标题缓存的风险。

## Consequences

- 老 host 上的实际表现：827 行全是 id、只有一个 "Unlabeled workspace" 分组、三个开关一个都不减行、
  `session.titles` 回 `unknown-method` 时日志一行 `WARN` 而界面无变化（`docs/evidence/ui-2026-10-16-roster-names-*.png`）。
- 名册名称与 id 分开缓存，进程内不失效：host 重命名不会在本进程内刷新（要等新会话或重启）。
- `RemoteSession.displayName`（前 18 字符）随之删除，标签解析只有一个家（`Roster.label`）。
- **未证明**：设备上的拖拽换序手势本身。AX 通道能给行打 `Reorder <label>` 句柄、能证明编辑态已开，
  但 `drag` 只能落到全局输入通道，实测把列表滚动而不是换序；手动序的**生效与持久化**改用
  `defaults write` 播种序列后重启复验（顺序改变 + 被过滤的重排回插由单测覆盖）。
