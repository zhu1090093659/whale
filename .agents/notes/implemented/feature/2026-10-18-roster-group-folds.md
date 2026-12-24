# Agent Note: 按工作区分组可折叠

Status: implemented

## Problem

"By workspace" 把名册切成若干段，但每段一展开就是整段行。宿主机上 68 个会话的名册一次铺满屏幕，操作者想回到某个工作区时要滚过所有别的工作区的行。分组只是一个视觉分隔，不是可操作的结构。

## Decision

分组标题本身变成控件：整行 44 pt 命中区，点击折叠/展开该组；标题保留工作区名与会话数，尾随一个旋转的 disclosure 标记，VoiceOver 读作按钮 + 名字 + 数量 + collapsed/expanded。默认全部折叠，包括从未碰过的组。

折叠状态写在 app 自己的 `UserDefaults` 键 `WhaleRosterOpenGroups` 下，按 `RosterGrouping.rawValue` 分组，值是 section id（`cwd:<path>`）的 JSON 集合。只记录"打开过"的 id，不保存屏幕快照：组消失再回来仍能找到旧答案，新组天然折叠。tree 分组里带子节点的父行也是组，其 id 加上所属 section 前缀后存在同一份记录的 `rows` 里；折叠父行隐藏整棵子树，展开只恢复子节点各自的旧状态。

搜索词非空或 running-only 开启时，所有有结果的组强制显示为打开，且该覆盖只读不写：清掉查询后回到原样。组标题在该状态下禁用（没有可记住的折叠动作）。

tree 分组里"哪些行是父行"由 section 自己一遍求出（相邻深度比较得到一个 id 集合），子树过滤与每个渲染出的折叠控件共用这个集合；若像最初那样在过滤循环和控件里各自 `firstIndex(where:)`，900 行的 section 每次 body pass 会退化成二次扫描。

分组模式不再是单一列表时，未命名工作区也画出标题（"Unlabeled workspace"）：标题是唯一能把折叠组重新打开的控制，没有标题的组一旦折叠就无法恢复。

## Alternatives considered

- **把折叠过滤放进 `Roster.sections`**：那会让 RemoteKit 的纯函数依赖 UI 偏好，且分组状态是屏幕选择而非协议事实；边界也明确不许动 RemoteKit。
- **每组一个 `@AppStorage` 标量**：键随分组模式与工作区路径动态生成，既无法声明成 property wrapper，也会在 UserDefaults 里留下无数散键；一个 JSON 记录更好审计。
- **保留未命名组无标题的现状**：省一行，但那个组永远不能折叠；与"每组默认可折叠"冲突。
- **tree 父行复用 section 展开逻辑而不做行级折叠**：无法表达"父折叠、子保留自己的状态"，tree 分组只剩整段折叠。

## Consequences

- 已有单列表视图不变：没有标题、所有行可见。
- 分组视图首次打开只剩标题行；这是本变更要的行为，也是名册第一次以"目录"而非"清单"出现。
- 折叠状态是一个无上限的 id 集合；一个长期使用的手机可能积累已消失工作区的 id，但每个 id 只有几十字节，换来的正是"消失再回来仍记得"。
- `-WhaleGrouping`、`-WhaleRosterFixture`、`-WhaleFoldSection` 是 DEBUG 下的截图/UI 测试入口，release 构建不读。
- UI 测试同时覆盖 section 折叠与 tree 父行折叠（父行控件标识符 `roster-subtree-<row id>`），并验证两者跨重启保留；900 行父行查找的 before/after 数字在 `docs/evidence/2026-10-18-roster-group-folds.md`。

## 修正：单列表被折叠状态吞掉（同日）

装到真机后 "By list" 一页只剩 "933 sessions" 和一片空白 —— 单列表那一段的 id 是 `all`，同一段又没有标题，于是它既被折叠状态判定为关闭，也没有任何控件能把它打开；分组模式的两条路径都有标题，所以测试与渲染都没照到这一页。

修法只有一处：`isSectionOpen` 对 `.single` 直接返回打开。折叠是"组"的概念，单列表就是名册本身，没有组可折。回归由 `testSingleListDrawsEveryRowAndNoHeading` 守住：断言三行都在、并且没有长出无法折叠的组标题。

教训记在 skill 的 pitfall-catalog（`~/.agents/skills/frontend-ui-ux-dev/references/pitfall-catalog.md`，P22）：一个只在新布局里成立的默认值，必须对旧布局显式豁免，否则"默认折叠"会把没有折叠控件的那一面清空。
