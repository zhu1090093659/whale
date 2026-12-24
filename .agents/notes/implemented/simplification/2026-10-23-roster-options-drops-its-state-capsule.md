# Agent Note: 名册选项按钮只剩一个字形，不再随筛选状态换样式

Status: implemented

## Problem

名册 chrome 行右端那个 `roster-options` 菜单按钮一直有两个样子：scope 全是默认值时是 accent 色的
`settings` 字形，一旦分组、排序或隐藏开关任一项变了，就换成 `filterListCircle` 字形、压 onAccent
白墨、底下一枚 `accentFill` 胶囊。用户看到的正是第二种，要求去掉那枚外框胶囊，并且筛过之后这个
按钮的样式不要再变。

## Decision

- 按钮恒为 accent 色的 `settings` 字形、44pt 命中区、没有背景胶囊；两种 scope 状态下像素一致。
- "名册被筛过"改由已经在屏幕上的东西回答：计数行（`367 of 1132 sessions`，见
  [SessionListView](../../../../ios/App/SessionListView.swift) 的 `countLabel`）、running 芯片
  自己的填充，以及这个按钮本来就有的 `accessibilityValue`（分组/排序/过滤的文字）。
- 随之删掉没有读者的模型事实：`RosterQuery.isDefaultScope` 与 `RosterFilters.activeCount` 只服务
  这一个样式分支，一并移除；`RosterControls.scopeIsDefault` 这条传参链同时删除。

## Alternatives considered

- **保留字形切换、只去掉胶囊**（默认 `settings`、筛过 `filterListCircle`，都不带底）：用户要的是
  按钮样式不变，字形与色相一起换仍然是变；一个图标在两个状态间换隐喻，读者要么认错，要么得先学会它。
  落选。
- **用描边或 tint 深浅代替胶囊**：还是让这个按钮汇报"名册被筛过"，只是把一种形状换成另一种。问题不在
  胶囊这个形状，而在这类汇报不该由按钮的样式承担。落选。
- **留着 `isDefaultScope` 备用**：没有读者，且它的 doc 描述的正是早已删除的摘要行，事实与代码已经
  不同步；留着的成本是下一个人要重新判断它还算不算数。落选。

## Consequences

- 取代 [2026-10-16 名册命名与分组](../feature/2026-10-16-ios-roster-names-groups.md) 第 4 条里
  "scope 不是默认值时，闭合菜单也能看出名册被筛过"的那一半：可见线索现在只在计数与芯片上，VoiceOver
  仍从 `accessibilityValue` 听到完整 scope。
- 一旦有人把计数行挪走，这条可见提示就没有替代品；那时该给计数或芯片加线索，而不是把胶囊加回按钮。
- 命中区与位置未变：44pt，右缘仍在原来的列上；按钮仍是 `Menu` 的 label，`accessibilityIdentifier`
  仍是 `roster-options`，现有 UI 用例按标识符查找，不受影响。
- 门禁：`make check`（1005 tests、结构校验、对齐守卫）与 iphoneos 构建；像素观感待装到真机后由用户确认。
