# Agent Note: 输入条的密度阶梯只剩一档，另两档的分支是死的

Status: implemented

## Problem

[ComposerControls.swift](../../../../ios/App/ComposerControls.swift) 的输入条曾有一枚三档的密度枚举 `ChipDensity`（`full` / `compact` / `icon`），而 `ComposerControlBar.body` 把密度写死成 `row(.icon)` —— `row(_:)` 在全仓只有这一个调用点、这一个取值。于是两个 chip 里除 `icon` 之外的两档视图分支从来不会被求值：`PermissionChip` 的 :146-159 与 `ModelChip` 的 :188-228，其中 `case .full:`（:147 / :189）与 `case .compact:`（:152 / :207）合计 47 行（:147-156 十行、:189-225 三十七行）。同一原因让两处 `horizontalPadding` 的三目（:142 / :184）只剩第一项会被取到，也让 `PermissionChipData.shortName`（:120-122）的唯一读者落在 :156 的 `.compact` 分支里。

代价不是行数，是读法：这 47 行仍要编译、仍定义两个组件的形状，并且读起来像「这一行会按宽度退三档」。文件头的注释还在讲一个已经不在本类型里的机制 —— :39-42 说 "`ViewThatFits` chooses the density for the whole row"，而本文件仅存的 `ViewThatFits`（:318）属于 `UsageLine.readings`，是另一个组件。

这件事的归属不是本条：[icon-only 控制](../feature/2026-10-17-icon-only-composer-controls.md) 已经定下 "The density is fixed at `icon`"，[model chip 挪到发送键旁](../feature/2026-10-20-model-chip-beside-send.md) 第 15 行复述过同一条。那两条记录拥有「固定 icon」这个决定；本条只处理它们没有回头收掉的残留：枚举本身、另外两档的分支，以及一句停在改前的注释。

## Decision

残留全部收掉，`ComposerControls.swift` 里不再有 `density` 这个词：

1. `ChipDensity` 枚举删除；`ComposerControlBar.body` 内联那一行 HStack，只为一件事存在的 `row(_ density:)` 一起删，`PermissionChip` 与 `ModelChip` 不再收密度。
2. 两个 `switch density` 删除，各只留 `glyph`。`ChipButton` 的 `horizontalPadding` 与 `iconOnly` 两个参数**一并删除**：它们各自只剩一个取值，是恒值旋钮而不是通用壳的旋钮；`horizontalPadding: 0` 的那次 padding 直接去掉（0 本来不产生任何布局），`iconOnly` 恒真后的 `frame` 写死 `DS.Metric.iconOnlyTarget`。两个调用点各少两行。
3. `PermissionChipData.shortName` 删除（唯一读者是 `.compact` 分支）。`ModelChipData.shortName` 保留：`valueText` 还在读它（:162）。
4. 文件头那句 `ViewThatFits` 改写成「每个 chip 只有字形，是一份固定布局而不是回落阶梯」，并指向 2026-10-17 的记录；`body` 里那段「曾经从 full 退到 compact」的历史同期改成不带档位的说法。

VoiceOver 的输出不变：两档共享同一对 `accessibilityLabel` / `accessibilityValue`，落到 `ChipButton` 上；删掉的两个分支从来不在那条路径上。

## Alternatives considered

- **保留三档，改回 `ViewThatFits` 让宽度决定**：这正是 [icon-only 控制](../feature/2026-10-17-icon-only-composer-controls.md) 已经否掉的那条（它的 Alternatives 第一条），chip 的宽度又会随当前权限与模型的长短变，后来的控件仍要跟文字抢位置。
- **只删 `.full`，留 `.compact` 与一个密度参数**：参数仍只有一个调用点、一个取值，死面少一半而 diff 一样大；留下的两档还会被读成「另有一条窄行在用它们」。
- **把 `ChipDensity` 提升进设计系统**：单档的阶梯不是系统级角色，提升等于给别处发一张「再长一条密度阶梯」的许可。
- **只加注释说明另两档暂不使用**：注释不阻止分支腐烂，而这次要收掉的恰恰就是那两个分支本身。

## Consequences

- 验收实跑（grep 与语法解析，不靠构建；输出见本轮交付报告）：
  - `grep -rn -w ChipDensity Remote/Sources Remote/App Remote/UITests Remote/Tests` 为 0 行。
  - `grep -cw density Remote/App/ComposerControls.swift` 为 0（连同注释里的词一起消失）。
  - `grep -c '\(\.full\b\|\.compact\b\)' Remote/App/ComposerControls.swift` 为 0。
  - `grep -rn shortName Remote/App` 只剩 `ModelChipData` 的两行（声明 :106 与 `valueText` 的读取 :162）以及 `SessionDetailView.swift` 传参的两处；`PermissionChipData.shortName` 无命中。
  - `xcrun swiftc -parse Remote/App/ComposerControls.swift` 退出 0。
- 删掉的是不可达分支，没有截图能证明「它原来不出现」：渲染路径自始至终只有一条。**App 未编译验证**，理由与同一轮的 [可选行收成一份](2026-10-23-composer-choice-row-two-copies.md) 相同（并行会话在改 `DesignSystem.swift` 与 `Remote/UITests/`）。
- 两枚 UI 用例没跑：ComposerUITests.swift (`Remote/UITests/ComposerUITests.swift`, retired) 的 `testPermissionChipOpensPresetsWithCurrentMarked` 与 `testModelChipOpensGroupsAndTheEffortLadderBelow`。它们量的 chip 帧原本走 `ChipButton` 的 `iconOnly` 分支，现在那条分支不再由参数选择、而是写成常量 `DS.Metric.iconOnlyTarget`；帧的值没有变，但用例仍未跑。
- 两个 chip 的字形大小本来就不一致：权限 chip 19pt（`DS.Metric.iconOnlyGlyph`）、模型 chip 15pt。改前 `density` 恒为 `.icon`，落地值就是 19 与 15；本轮按原值留，没有顺手统一——统一是视觉变更，不在本条里。
- `SessionDetailView.swift` :1467 那句 "and the send key keeps its slot at every density" 仍写着 `density`。它不在本轮的文件边界内，留成未做项；它描述的行为（键位不挪）依然成立，只是用词停在改前。
- 那两条拥有「固定 icon」决定的记录（[2026-10-17](../feature/2026-10-17-icon-only-composer-controls.md)、[2026-10-20](../feature/2026-10-20-model-chip-beside-send.md)）正文没有改写：它们记的是决定本身，本条只收残留，不是取代。
- 将来真需要一档带字的 chip，阶梯要重新长出来。这是本条的价钱，写在这里而不是留给下一个人去发现。
- `PermissionChipData.shortName` 的「取第一个词」规则随它消失；别处若需要，`name.split(" ").first` 是一行。
