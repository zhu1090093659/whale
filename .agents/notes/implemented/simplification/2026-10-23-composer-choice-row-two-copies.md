# Agent Note: 输入条两张 sheet 的可选行只留一份

Status: implemented

## Problem

[ComposerControls.swift](../../../../ios/App/ComposerControls.swift) 里曾有两个私有方法逐字同构：`PermissionSheet.row(name:detail:selected:)` 与 `ModelSheet.modelRow(_:selected:detail:)`。同为首基线 HStack、同为主次两行、同一个 `Spacer(minLength:)`、同一枚 `DSGlyph(.check, size: 13)` 配 `DSStatusRole.accent.textColor`、同一条 `accessibilityLabel("Selected")` 与 `dsOpticalMark(.l1)`，连那三行解释注释都一模一样。

它们已经不是同义词而是两份实现，证据是两份已经漂移：一份写 `if let detail, !detail.isEmpty`，另一份写 `if let detail`。第二份遇到空字符串会画一行空的 `Text`，多占一行的位置——今天没人传空字符串，所以看不出来。

同一家族在别处还有两处：[CreateSessionSheet.swift](../../../../ios/App/CreateSessionSheet.swift) :339-341 自己写着「这是同一族的第二种拼法，等这行被提升进设计系统时，它一起走」；[TaskDetailView.swift](../../../../ios/App/TaskDetailView.swift) 的 `TargetChoiceRow` 是第三处，而它已经用 `DSColor.accent`（图形档）而不是 `DSStatusRole.accent.textColor`（文字档）——同一枚对勾的颜色由两个令牌决定。

## Decision

`ComposerControls.swift` 里只有一个私有 `ChoiceRow`（:1085）：首基线 HStack、主次两行、`Spacer(minLength:)`，选中时画对勾（`DSStatusRole.accent.textColor`、`accessibilityLabel("Selected")`、`dsOpticalMark(.l1)`）。五个调用点共用它：`PermissionSheet` 的预设行（:1147）与「在跑」行（:1165），`ModelSheet` 的两条分支（:1236、:1243），`EffortSheet` 的努力阶梯（:1340）。

- 名字与详情由调用方给（`name:` / `detail:`），行本身不再知道自己是权限行还是模型行；原来两份各读 `option.name` / `choice.name` 的差别因此消失。
- 空 `detail` 判定取并集：`if let detail, !detail.isEmpty`。`modelRow` 那半边遇到空字符串会画一行空 `Text`，合并后两边都不画。
- `EffortSheet` 那一行多出来的 "default" 尾注走一个可空的 trailing 槽（`trailing: Text?`），只在未选中时画；选中时槽位被对勾占着，与它原来的 `if current … else if default` 同义（两者同时成立时只画对勾）。
- 提案期把调用点数成「各一次」，落地时是五个：两份实现原本各自都有两个调用点（`row(...)` 两处、`modelRow(...)` 两处），`EffortSheet` 的内联行是第五处。
- 2026-10-29：`EffortSheet` 随档位滑块改造整条删除，`trailing` 槽与那一行一起消失，调用点回到三个（`PermissionSheet` 两处、`ModelSheet` 一处）。见 [档位滑块摆在模型页顶上](../feature/2026-10-29-one-gear-per-model-on-the-model-page.md)。

## Alternatives considered

- **提升进设计系统（`DS`）**：这是 `CreateSessionSheet` 注释里预告的方向，但 [liquid-glass 记录](../feature/2026-10-16-liquid-glass-design-system.md) 把「跨三个归属者的纯维护性提升」推迟过一次。放进设计系统就要同时定义它对 Dynamic Type、对 `dsOpticalMark` 的出口，以及三处调用点的差异参数——那是设计系统的一次扩张，不是一次收口。本轮仍然没做。
- **连 `CreateSessionChoiceRow` 一起合并**：它的「实心圆点」是有意区别于对勾的另一种记号，合并属视觉变更。
- **按 `TargetChoiceRow` 的颜色统一**：那会把文字档的对比度降到图形档，等于用一次无障碍回退换一致性。
- **保留两份，只补一条「改一处也要改另一处」的注释**：注释不阻止漂移；这两份的漂移已经发生了，只是今天还看不见。

## Consequences

- 验收全部用 grep 与语法解析，不靠构建（实跑输出见本轮交付报告）：
  - `grep -n 'private func row(name:\|private func modelRow(' Remote/App/ComposerControls.swift` 为 0 行。
  - `grep -n 'ChoiceRow' Remote/App/ComposerControls.swift` 命中 6 行：一条声明（:1085）与五个调用点（:1147、:1165、:1236、:1243、:1340）。
  - `grep -n 'DSStatusRole.accent.textColor' Remote/App/ComposerControls.swift` 只命中 :1118，即 `ChoiceRow` 里那枚对勾；选中对勾的颜色没有换令牌。
  - `xcrun swiftc -parse Remote/App/ComposerControls.swift` 退出 0，语法层面干净。
- **App 未编译验证**：同一工作树有别的会话在改 `Remote/App/DesignSystem.swift` 与 `Remote/UITests/`，`xcodebuild` 既慢又会把别人的半成品算进结果。`swiftc -typecheck` 也不可行——`Iconoir` 是包内依赖，单文件类型检查找不到模块。所以「`Text?` 作为可空视图槽（`Optional<Text>` 是 View）」与「三元表达式推出 `Text?`」两件事只由读码保证，没有编译器背书。
- 两枚 UI 用例没跑：ComposerUITests.swift (`Remote/UITests/ComposerUITests.swift`, retired) 的 `testPermissionChipOpensPresetsWithCurrentMarked` 与 `testModelChipOpensGroupsAndTheEffortLadderBelow` 都点在被合并的调用点上。没有构建就没有这两项证据；下一轮整体构建时补。
- 「两种外观下各一张截图」这条验收同样没做：没有构建就没有可截的 App。
- 尾注槽选的是 `Text?` 而不是泛型视图槽：今天只有一个 "default" 文本，用泛型还要再加一个 `EmptyView` 的特化 init。尾注将来若长成复合视图，这个槽要先换型——这是显式选择的最小形状，不是没想过。
- 跨文件的两处原样留着：`TargetChoiceRow`、`CreateSessionChoiceRow`。本轮的文件边界只有 `ComposerControls.swift`，而且它们的记号和颜色本来就与这两行不同。
- 下一轮若真把它提升进设计系统，这次抽出来的私有行要再搬一次——搬两次的成本已记在这里，不是意外。
- 行号会继续漂：本记录里 `ChoiceRow` 的位置在落地时用 `grep -n` 复算过（声明 :1085），`## Problem` 里那三处旧位置（1223-1247 / 1370-1394 / 1416-1437）是改前的历史，不再成立。查位置以 `grep` 为准，不以本文件为准。
