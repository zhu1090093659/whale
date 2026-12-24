# Agent Note: project.yml 里的 iOS 版本只写一处

Status: implemented

## Problem

[Remote/project.yml](../../../../ios/project.yml) 里字符串 `"26.0"` 曾经写了 8 次，全部是同一件事（这个 app 与两个扩展的最低 iOS；下表是改动前的行号）：

| 行 | 写法 | 属于谁 |
|---|---|---|
| 17 | `options.deploymentTarget.iOS: "26.0"` | 项目级默认 |
| 114 | `deploymentTarget: "26.0"` | Whale 目标 |
| 147 | `settings.base.IPHONEOS_DEPLOYMENT_TARGET: "26.0"` | Whale 目标 |
| 169 | `deploymentTarget: "26.0"` | WhaleUITests 目标 |
| 191 | `deploymentTarget: "26.0"` | WhaleWidgets 目标 |
| 213 | `settings.base.IPHONEOS_DEPLOYMENT_TARGET: "26.0"` | WhaleWidgets 目标 |
| 224 | `deploymentTarget: "26.0"` | WhaleShare 目标 |
| 243 | `settings.base.IPHONEOS_DEPLOYMENT_TARGET: "26.0"` | WhaleShare 目标 |

代价不是这 8 行，是它们要人保持一致：升一次 iOS 版本要动 8 处，其中 5 处是同一个 `deploymentTarget` 键、3 处是同一个 build setting。漏掉一处时，XcodeGen 会把两个值写进同一个 build setting，谁生效取决于合并顺序——这一点至今没有门禁看管。

当时唯一能读出来的反证：WhaleUITests 目标只有 `deploymentTarget`，`settings.base` 里没有 `IPHONEOS_DEPLOYMENT_TARGET`，而生成的工程照样给它的两个配置写了该 setting。也就是说 target 级的 `deploymentTarget` 不是这个 setting 的唯一来源，那 3 行显式 build setting 在机制上多余。

## Decision

项目级 `options.deploymentTarget.iOS`（第 17 行）是 iOS 版本的唯一权威，`"26.0"` 在 spec 里只写这一处。四个目标各自那 4 行 `deploymentTarget` 与 3 行 `settings.base.IPHONEOS_DEPLOYMENT_TARGET` 全部删除：目标不声明自己的最低版本时，XcodeGen 不在它的 `XCBuildConfiguration` 里写这个 setting，由 Xcode 按同名配置从项目级继承。

判据是重生成后的 diff，不是读文档推断。基线：`git status --porcelain Remote/Whale.xcodeproj` 为空，`project.pbxproj` 1123 行、10 处 `IPHONEOS_DEPLOYMENT_TARGET = 26.0;`。

第一次生成（spec 未改，目的是把当时的未跟踪新文件带进工程）：`4 insertions(+)`，零删除，新增的 4 行全是 `UITestSupport.swift`——`PBXBuildFile`、`PBXFileReference`、`UITests` 组的一个子项、`WhaleUITests` 的 Sources 阶段各一行。没有 UUID 重排、没有顺序变化，说明 2.45.3 对这份 spec 的产物逐字节可复现。

第二次生成（spec 删掉 7 行之后）：`4 insertions(+), 8 deletions(-)`。8 条删除就是四个目标各两个配置里的 `IPHONEOS_DEPLOYMENT_TARGET = 26.0;`，4 条新增仍是那 4 行 `UITestSupport.swift`，与第一次逐字相同。即这 7 行 spec 在产物里的贡献是零：每一条都只是往同一个 setting 写同一个值。

落点：`grep -c 'IPHONEOS_DEPLOYMENT_TARGET'` 从 10 变成 2，剩下两条在 `PBXProject "Whale"` 的 Debug 与 Release 配置里（`21DB307DB307778FAC9E33E0`、`99FCA04DAFF0205DAAC092CB`），四个 `PBXNativeTarget` 的八个配置一个都不再写它。`plutil -lint` 通过。

同一个工程重生成还交付了第二个目的：`WhaleUITests` 的 Sources 阶段现在是 19 个文件（原有 18 个 `*UITests.swift` 加 `UITestSupport.swift`），`grep -c 'UITestSupport'` 从 0 变成 4。spec 对 `UITests` 是整目录扫描，spec 不用改；已提交的 pbxproj 却是显式文件清单，不重生成工程，那个新文件就不在编译单位里。

## Alternatives considered

- **只删 3 行 build setting，不动 4 行 `deploymentTarget`**：落选——iOS 版本仍写 5 次，人工一致性的账还在。diff 证明这一步能与第一步一起做：四条 `deploymentTarget` 与三条 build setting 同值，删掉后产物里一个值都不少。
- **两处都留着，在 spec 里加注释说明「这两处要一起改」**：落选。注释不能执行，而且正是本记录要拆掉的那份人工一致性义务；本仓更愿意让一处成为权威、另几处不存在。
- **用 XcodeGen 的 `settingGroups` 抽出共用 build setting**：落选。它适合 `SWIFT_VERSION`、`CODE_SIGN_STYLE`、`ENABLE_USER_SCRIPT_SANDBOXING` 这类每目标重复的键，而 iOS 版本已经由 `deploymentTarget` 这个专门选项表达；抽组只会让「版本号写在哪」更难找。
- **保留目标级的 `deploymentTarget`、只删项目级那一行**：落选。那等于把权威放到四份副本上，将来要改版本得改四处，比改动前更糟。
- **把版本改成从一个环境变量读**：落选。一处常量换成一个需要每次设置的环境变量，是把可读性换成不可复现。

## Consequences

- 可重复执行的判据：`grep -c '26.0' Remote/project.yml` 为 1（只剩第 17 行）；`grep -c 'IPHONEOS_DEPLOYMENT_TARGET' Remote/Whale.xcodeproj/project.pbxproj` 为 2；`grep -c 'UITestSupport' Remote/Whale.xcodeproj/project.pbxproj` 为 4。
- 将来某个扩展真要不同的最低版本，就在那一个目标里加一行 target 级 `deploymentTarget`——那是覆盖，不是重复；覆盖会重新出现在该目标的 `XCBuildConfiguration` 里。
- 生效值靠 Xcode 的同名配置继承，本次没有用 `xcodebuild -showBuildSettings` 复核（构建由统一入口跑）。产物里四目标的配置不再写这个 setting、项目级仍写 `26.0`，与继承语义一致；若构建或 UI 用例暴露出目标侧版本不对，症状会直接指向这条继承。
- 丢掉逐目标的显式声明：看 spec 的人不再一眼看到「四个目标都是 26.0」，要回到第 17 行才知道。
- 判据的前提是生成器自身可复现。本机 XcodeGen 2.45.3 两次生成都没有 UUID 抖动，换版本可能带来无关差异；本仓把生成的工程提交进仓库，重生成前先记基线仍是必要动作。
- 本记录不处理 `SWIFT_VERSION`（4 次）、`TARGETED_DEVICE_FAMILY`（4 次）、`CODE_SIGN_STYLE`（4 次）这些每目标重复的键：它们是 XcodeGen 逐目标设置的常规写法，且扩展目标与 app 目标的取值有朝一日可能分叉（`APPLICATION_EXTENSION_API_ONLY` 就是这样分叉的），合并它们要另开一条记录并给出分叉方案。
- 不碰另一处相似的事实：[Remote/Package.swift](../../../../ios/Package.swift) 的 `platforms:` 是 SwiftPM 的输入，与 XcodeGen 的 spec 属于两个构建系统各自的输入，不能合并成一处。
- 顺便纠正一条推论：[2026-10-26-uitests-share-one-support-file](2026-10-26-uitests-share-one-support-file.md) 里「新文件不需要进任何清单」对 spec 成立，对已提交的 pbxproj 不成立——那 4 行 diff 就是反证。
