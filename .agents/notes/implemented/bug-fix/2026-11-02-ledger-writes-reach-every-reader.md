# Agent Note: 账本写入信号贯通与名册设备名即时同步

Status: implemented

## Problem

在多主机切换界面落地后（见 [2026-11-01-multi-host-switcher-and-chip-ui.md](../feature/2026-11-01-multi-host-switcher-and-chip-ui.md) 与 [2026-11-02-roster-head-device-name-and-icon-pair.md](2026-11-02-roster-head-device-name-and-icon-pair.md)），真机验证与界面实测暴露出设备重命名后状态不同步的缺陷：

1. **现象**：在 Devices 面板把当前设备改名后，面板自己的行立刻显示新名，名册头部（`HostChip`）却仍旧名。真机 2026-11-02 08:13 帧：面板里这台叫 Mac 且是当前设备，名册首行仍是 8957f5eb1356…sh-market.com。重启 App 就正常，说明盘上是对的、屏上是旧的。
2. **根因**：`HostLedger` 是 `UserDefaults` 里的值类型，`AppModel.hosts` / `activeHost` 每次都从 ledger 当场读，Observation 看不到 ledger 内部的写入——改名不改任何被观察的属性。面板当时用本地 `@State ledgerWrites` 计数自救，所以只有那张表会重画；其余每个读账本的屏都没有信号。

## Decision

本决策彻底取代 [2026-11-01-multi-host-switcher-and-chip-ui.md](../feature/2026-11-01-multi-host-switcher-and-chip-ui.md) 第 5 条决策中采用的本地 `ledgerWrites` 临时将就方案。将账本修改信号收拢至模型层，建立确定性的响应式依赖：

### 1. 模型层统一引入 `ledgerRevision` 并建立读取依赖与写入广播
- **代码依据**：[Remote/App/AppModel.swift:986, 996, 1002, 1024, 1035, 1037, 1074, 1087, 1088, 1147, 1224, 1225, 1252, 1258, 1265, 1293, 1322, 1328, 1329](../../../../ios/App/AppModel.swift)。
- **规则与实现**：
  - `AppModel` 增加 `private(set) var ledgerRevision` 版本计数（[AppModel.swift:986](../../../../ios/App/AppModel.swift)）；
  - `hosts`（[AppModel.swift:996](../../../../ios/App/AppModel.swift)）、`activeHost`（[AppModel.swift:1002](../../../../ios/App/AppModel.swift)）、`canAddAnotherHost`（[AppModel.swift:1024](../../../../ios/App/AppModel.swift)）三个读取入口先 `_ = ledgerRevision` 再读 ledger（让读账本这件事带上依赖）；
  - 所有写入口——`renameHost`（[AppModel.swift:1035](../../../../ios/App/AppModel.swift)）、`move`（[AppModel.swift:1074](../../../../ios/App/AppModel.swift)）里的 `setActive`（[AppModel.swift:1087](../../../../ios/App/AppModel.swift)）、`pairHost(origin:token:relayOrigin:)`（[AppModel.swift:1147](../../../../ios/App/AppModel.swift)）的 `add`（[AppModel.swift:1224](../../../../ios/App/AppModel.swift)）、`forgetHost`（[AppModel.swift:1252](../../../../ios/App/AppModel.swift)）的 `forget`（[AppModel.swift:1258](../../../../ios/App/AppModel.swift)）、以及账号接管（[AppModel.swift:1293](../../../../ios/App/AppModel.swift)）时的批量 `add`/`setActive`（[AppModel.swift:1322, 1328](../../../../ios/App/AppModel.swift)）——统一调 `ledgerWrote()`（调用点：[AppModel.swift:1037, 1088, 1225, 1265, 1329](../../../../ios/App/AppModel.swift)）。

### 2. 清理面板私有计数，消除重复信号源
- **代码依据**：[Remote/App/HostSwitcherSheet.swift:46, 72](../../../../ios/App/HostSwitcherSheet.swift)（删掉之后的样子：第 46 行 `DSSheetScaffold(title: "Devices")`、第 72 行 `.sheet(item: $presented)` 锚点）。
- **规则与实现**：`HostSwitcherSheet` 里原来的 `@State ledgerWrites` 与 `body` 顶部对它的读取已删除；`commit`、`forget` 不再自增；配对子表的 `.sheet(item:)` 不再挂 `onDismiss` 计数：同一个事实不再有两份信号。

### 3. 端到端测试覆盖：改当前设备并断言名册头部芯片同步
- **代码依据**：Remote/UITests/MultiHostUITests.swift:247-299 (retired) 与 [Remote/App/HostChip.swift:27, 50-52](../../../../ios/App/HostChip.swift)。
- **规则与实现**：`Remote/UITests/MultiHostUITests.swift` 新增 `testRenamingTheCurrentDeviceReachesTheChipsName`——改的是**当前设备**（芯片所指的那台），提交后关面板，断言 `host-chip` 的可访问性标签以新名开头。

## Alternatives considered

- **保留 `ledgerWrites` 只给名册补一个计数**：落选。同一事实两份信号，终会漂移；若后续再有第三处读取账本的界面，仍会面临遗漏与不同步。
- **把 `HostLedger` 改成引用类型或 `@Observable` 持有者**：落选。跨层重构，本次不做，仍是后续解法。
- **让每个读账本的屏各自计数**：落选。同上，N 份信号，不仅繁琐脆弱，更违背了单一信号源的响应式设计原则。

## Consequences

- 修复了设备改名后名册头部滞留旧名的缺陷，重命名、配对与删除即时穿透至所有读取账本的视图；
- 清除了 `HostSwitcherSheet` 中的人工信号桩，模型层单一信号源归一；
- 增加了针对改名穿透至名册头部的自动化 UI 测试；
- 替代并终结了 [2026-11-01-multi-host-switcher-and-chip-ui.md](../feature/2026-11-01-multi-host-switcher-and-chip-ui.md) 中关于 `ledgerWrites` 的已知将就。

### 证据
- Duo 模拟器（7FF35C34-5E51-40DF-8A6D-A5B52CE8C477）：`Test Case ... testRenamingTheCurrentDeviceReachesTheChipsName passed (29.369 seconds)`，`** TEST SUCCEEDED **`。
- 真机 iPhone 17（00008150-001C225C3EBB401C）这条新用例**没跑成**：两次 `xcodebuild test` 都在 runner 引导阶段失败，报 `The test runner exited with code 74 before establishing connection`（本仓既有的 DTX 通道间歇性问题），因此真机侧没有这条用例的读数；真机上的 before 帧来自 08:13 的截图。
