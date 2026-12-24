# Agent Note: 名册的取景选择跨重启保留

Status: implemented

## Problem

名册屏幕的取景是三样东西：分组（By list / By workspace / By workspace tree）、排序（recent / manual）和两个隐藏开关（空白会话、子代理会话）。它们原本是 `@State`，也就是说每次启动都回到出厂值。操作者把名册切成"按工作区、藏掉子代理"，杀掉 app 再回来，得到的是一张替他选好的页面：昨天切的那一刀，今天要重切。

同一个变更里还有第二件事：桥接侧正在改成不再下发归档会话，手机上"Hide archived sessions"这个开关背后就没有东西可挡了。

## Decision

三样选择都写进 `UserDefaults` 的一个键 `WhaleRosterScope`，值是 JSON 的四个字段（`grouping` / `ordering` / `hideBlank` / `hideSubagent`），读取宽容：字段缺失、类型不对、旧构建留下的枚举名不认识，都退回该字段自己的默认值。因此首次启动——这台设备什么都没存过，或者存的东西读不出来——仍然是 By list、recent、两个开关都关。

写只发生在用户改动上。屏幕上不再直接持有三个 `@State`，而是持有一个 `RosterScope`；每个控件绑的是 `Binding(get:set:)`，setter 走 `setScope`，它先构造新值、与旧值比较，相等就直接返回，不落盘。body pass 只读，没有 `onAppear`/`onChange` 在渲染路径上写盘。这与同文件里 `RosterFoldState` 的手法一致：都是 app 自己的 UI 偏好，都在 `UserDefaults`，都在设置成 `@State` 只读一次。

DEBUG 的 `-WhaleGrouping workspace|tree` 仍然赢。它现在读作 `RosterGrouping.debugOverride`（取代了原来返回"启动默认值"的 `launchDefault`），而这个值**不放进** `RosterScope` 里：屏幕另有一个 `@State groupingOverride`，显示用 `groupingOverride ?? scope.grouping`。两者不打架的原因很直接——存盘的那份记录里根本没有 override 这个词，`save()` 只写 `scope`。另外，菜单里点任何分组都会先把 override 置空、再写记录，所以"启动参数只影响这一次启动，用户一点就以用户的为准"；这也保证 UI 测试里"先被参数强制 tree，再点 By workspace"不会出现点了没反应。

归档不再是开关，而是规则：`Roster.passes` 第一行是 `if session.archived == true { return false }`，排在两个开关与搜索之前。`RosterFilters` 去掉 `hideArchived`（`activeCount` 只数两个开关），菜单的 Filter 段只剩两项，屏幕朗读的 scope 也只念剩下两项。

## Alternatives considered

- **三个独立的键（`WhaleRosterGrouping` / `WhaleRosterOrdering` / `WhaleRosterFilters`）**：每样一个键，天然保证"改 filters 不会把 override 的分组写回去"；但三样选择本来是一个东西（同一个屏幕的同一次配置），读取点会散成三处，"三样一起恢复"这件事也没有地方表述。改成一份记录、override 不进记录，隔离效果相同，读取仍只有一处。
- **给 `RosterFilters` 加 `Codable`，把 `RosterQuery` 那半边直接存盘**：`RosterFilters` 属于已发布的 RemoteKit，为一个屏幕偏好给它加编码协议，等于把包的内存形状钉在某个存储格式上；而且 `RosterQuery` 里还有搜索词和 manualOrder（后者已有自己的键），一起存就多出两份互相矛盾的真相。存储格式留在 app 层。
- **用 `.onChange(of:)` 保存**：也能做到"只在变化时写"，但 `onChange` 只看得见值，看不见"这是谁改的"；override 与记录分不开，就很容易在某个无关改动里把 override 一起写回去。
- **保留开关，只在宿主声明 `session.list.omit-archived.v1` 时把它藏起来**：§16.1 说这个能力名就是"给客户端观察"的，确实可以这么做。但同一块屏幕上会出现两套行为（老桥有开关、新桥没有），而那个开关唯一的作用是"把归档行放出来"——正是 §16.4 说客户端不该提供的东西。删掉之后老桥的行也进不来，行为只有一套。
- **保留归档开关，等桥接改完再删**：那会在屏幕上留一个没有任何行为的控件；而且桥接改完之前，老 host 仍在下发归档会话时手机上没有任何手段挡住它们。规则化之后，老 host 的行也进不来。
- **让 UI 测试直接改写 `UserDefaults` 来制造前置状态**：测试不该替产品写它的记录；沿用 `-WhaleRosterScope '{}'` 这个 argument domain 遮蔽（与折叠状态同一手法），既能从"什么都没存过"开始，又不碰真实记录。

## Consequences

- 首次启动的页面没变，变的是第二次启动回到上次的样子。存过的记录在旧构建上不存在，回退安装一次就是"什么都没存过"，页面回出厂值，不崩。
- 记录是一个键、一条命令可审计：`defaults read dev.dsh.Whale WhaleRosterScope` 或读容器里的 `Library/Preferences/dev.dsh.Whale.plist`。
- 归档会话在手机上不再有任何出现路径。[protocol-v1](../../../../docs/protocol-v1.md) §16（并行的桥上那次变更，commit 8d04c8c）已经把宿主那半边钉下来：`session.list` 不再发归档行，`hello.r.minor` 4→5，并新增可观察的能力名 `session.list.omit-archived.v1`。§16.4 同时写明"新客户端在旧桥（minor ≤ 4）上必须自己隐藏归档行，不得把宿主会替我过滤当前提"——`Roster.passes` 的第一行就是这条要求的实现。§9 里"`archived` 缺失即不做该档筛选"仍然描述行语义（缺键=未知），只是手机侧不再提供任何"显示归档"的路径，所以那一档筛选不复存在。
- 被取代的记录：归档档筛选出自 [2026-10-16-ios-roster-names-groups](2026-10-16-ios-roster-names-groups.md)；"UI 偏好存 `UserDefaults`、DEBUG 用 argument domain 遮蔽"这套手法出自 [2026-10-18-roster-group-folds](2026-10-18-roster-group-folds.md)，本记录沿用它，没有第二套。
- 代码落点：[RosterGroups.swift](../../../../ios/App/RosterGroups.swift)（`RosterScope`、`RosterGrouping.debugOverride`）、[SessionListView.swift](../../../../ios/App/SessionListView.swift)（三个 binding、去掉归档开关）、[Roster.swift](../../../../ios/Sources/RemoteKit/Roster.swift)（`passes` 与 `RosterFilters`）。
- 测试：RemoteKit 的 [RosterTests.swift](../../../../ios/Tests/RemoteKitTests/RosterTests.swift) 里 `archivedRowsNeverAppear` 覆盖"任何过滤组合 × 任何分组都不出归档行"，替代了原来的 `hideArchived`；UI 测试 RosterGroupingUITests.swift (`Remote/UITests/RosterGroupingUITests.swift`, retired) 里 `testScopeSurvivesRelaunch` 覆盖三样选择跨 terminate 往返并顺带断言归档开关已不在菜单里，`testDebugGroupingOverrideShadowsTheRecordWithoutReplacingIt` 覆盖上面那条"参数遮蔽但不写回、用户一点就接管"。
- `docs/evidence/2026-10-18-roster-scope-survives-relaunch.md`。
