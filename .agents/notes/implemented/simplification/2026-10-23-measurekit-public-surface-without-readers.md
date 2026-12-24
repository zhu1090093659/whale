# Agent Note: 测量仪里没有读者的公开面

Status: implemented

## Problem

`Sources/MeasureKit` 是探测内核，它的读者只有一个：App/ContentView.swift (`App/ContentView.swift`, retired)。那一个读者读的是 `lines`、`milestones`、`isProbing`、`dataPlaneUsable`、`statusLine`、`recoveryBanner`、`logFileURL`，而内核为界面准备的东西不止这些。

落地前，每一轮探测都把整枚 `ProbeRound` 追加进一个 `@Published` 数组，并按 2000 条上限裁剪（ProbeEngine.swift (`Sources/MeasureKit/ProbeEngine.swift`, retired)），而那个数组从第一轮起就没有读者：`grep` 全仓只剩下声明与写点。按上限估算，它常驻的是数百 KB 量级的、每条都带已拼好日志行与两份子结构的对象，并且每轮追加都会触发一次 `@Published` 通知。

同一类还有四处：`lastControl`、`lastDial` 同样只写不读；`currentGeneration` 在内部有读者（`escalateRecovery` 的 detail 里打 `lastGen=`），但它对外发布的那一层没有；Models.swift (`Sources/MeasureKit/Models.swift`, retired) 的 `ProbeRound.dataPlaneUsable` 与 AuthKeyStore.swift (`Sources/MeasureKit/AuthKeyStore.swift`, retired) 的 `isConfigured()` 连测试都不提（根包没有 `testTarget`，Package.swift (`Package.swift`, retired) 只有两个 target）；LogSink.swift (`Sources/MeasureKit/LogSink.swift`, retired) 的 `close()` 也没有调用点。

它们不是被别的层挡住，而是从来没有接线。文档里写明的读数是界面上五行关键时间戳（[measurement-protocol.md](../../../../docs/measurement-protocol.md)），仓库里没有任何消费方、计划或记录提到历史表。

## 复算（2026-10-26）

五项逐条按落地前的树复算，命令与命中如下；其中第三项按可见性收紧落地，不是删除。

1. `rounds`：`grep -rn 'rounds' Sources/ App/` 只命中 ProbeEngine.swift 的 :47（声明）、:276（append）、:277-278（裁剪）、:448（removeAll）。App 侧零命中。
2. `lastControl` / `lastDial`：命中 :54-55（声明）、:282-283（赋值）、:461-462（重置为 nil）；另有 :319 的字符串里的 `lastDialReason`，那是 `round.dial.reason`，不是这两个属性，落地后它原样留在日志字段里。
3. `currentGeneration`：:52（`@Published public private(set)`）、:161 与 :379（赋值）、:400（内部读者）。
4. `ProbeRound.dataPlaneUsable`（Models.swift:80）：全仓只有声明行。App 读的是 `ProbeEngine.dataPlaneUsable`（:50 声明、:151 / :284 赋值、ContentView.swift:145 读）。
5. `AuthKeyStore.isConfigured()`（AuthKeyStore.swift:64）与 `LogSink.close()`（LogSink.swift:36）：各只有声明行，零调用点。SmokeMain.swift (`Sources/TailscaleLinkSmoke/SmokeMain.swift`, retired) 自己 new 了一个 `SessionClock`，没有读 `ProbeEngine.clock`。

常驻成本按上限重算：`rounds` 到 2000 枚，每枚含一条约 130 字节的日志行（见 [measurement-protocol.md](../../../../docs/measurement-protocol.md) :121 的样例行）加两个子结构与一个 `Date`，约 0.4-1 MB；`lines` 的 3000 枚约 0.45 MB。两者都是只增不用的常驻面，每轮各触发一次 `@Published` 通知。这个量级不改变结论，只是把「数百 KB」落到可复算的范围；`lines` 有读者，本轮不动它。

下一层的事实：删掉 `rounds` 之后 `ProbeRound` 自身的六个存储属性与 `Identifiable` 也没有读者了——压进日志的是 `performRound` 里的局部变量 `line`，不是 `ProbeRound.line`。所以这一项的收益比最初估计的大。

## Decision

按「有读者才留」收口五处，一次改完、一次验证。

1. `ProbeEngine.rounds` 与 `inMemoryRoundLimit` 删除，连同每轮的 `append`、2000 条裁剪与 `resetSession` 里的 `removeAll`。`ProbeRound` 一并收成 `generation` + `control` + `dial` 三个存储属性——`evaluate` 真正消费的就是这三个；`line` 从来没有读者，`wallClock` 与三个 offset 字段、`id` 也都只有声明，`Identifiable` 的唯一用处是把 `rounds` 喂给 SwiftUI 列表，随 `rounds` 一起消失。`id` 走后 `runLoop` 的 `roundIndex` 与 `performRound(index:)` 的入参也没有读者了，两处一起收掉，不留一个只写不读的计数器。
2. `lastControl`、`lastDial` 的发布、赋值与重置全部删除。日志里的 `lastDialReason=` 是字段名，取 `round.dial.reason`，不受影响。
3. `currentGeneration` 从 `@Published public private(set) var` 收成 `private var`：`escalateRecovery` 仍读它拼 `lastGen=`，只是不再对外发布，也不再每轮触发一次 `@Published` 通知。这是可见性收紧，不是删除。
4. `ProbeRound.dataPlaneUsable` 删除。`ProbeEngine.dataPlaneUsable` 原样保留：App 读的是它（ContentView.swift:145），`performRound` 每轮照旧写它。
5. `AuthKeyStore.isConfigured()` 与 `LogSink.close()` 删除；`ProbeEngine.clock` 从 `public let` 收成 `private let`，属性本身留着——`ensureController` 还要把它传给 `NodeController`。

## Alternatives considered

- **留着 `rounds` 给将来的历史曲线**：这是它唯一可能的用途，但仓库里没有任何一处写过这个意图。真要历史，日志文件已经是逐轮完整记录（`push` 到 `sink.write` 的路径不动），从文件回读比常驻 2000 枚对象更省。
- **把 `rounds` 换成「最近 N 轮」的小窗口**：仍然是零读者的状态，只是变小；没有读者的小窗口和没有读者的大数组一样要维护。
- **只删 `rounds`，其余留着**：`lastControl` / `lastDial` 是同一类零读者字段，分两次改等于把同一次验证拆成两次构建。
- **连 `ProbeEngine.clock` 属性一起删**：会立刻编译失败——`ensureController` 用它构造 `NodeController`。这里能收的只有可见性。
- **连 `ProbeRound` 类型一起删**：`evaluate` 仍需要 `generation`、`control`、`dial` 三个值，删掉类型就得把它们拆成三个参数并改写 `evaluate` 的分支判断，多改一处判断逻辑而收益为零——那三个字段本来就要传。这里能收的是字段，不是类型。

## Consequences

- 验收事实（2026-10-26 实跑）：`grep -rn 'rounds\|lastControl\|lastDial\|isConfigured\|func close(' Sources/` 只剩一条命中，是 `ProbeRound` 那行日志里的 `lastDialReason=` 字段名，不是属性；`grep -rn 'round\.line\|wallClock\|tickOffsetSeconds\|controlOffsetSeconds\|dialOffsetSeconds' Sources/` 计数为 0；`make build` 通过（`Build complete! (12.20秒)`）；`make smoke` 退出码 0，打印 `Node.version=v1.104.1` 之后按既有预期报 `state write failed (-34018)`——无签名的命令行二进制拿不到 Data Protection Keychain；`bash scripts/check-structure.sh` 通过。
- 日志文件的首行到末行格式不变：`push`、`stamps.prefix` 与每轮那行 `gen= ctrl= dial=` 的拼装一字未动，删掉的只是同一份数据的另一个副本。
- App 侧本轮零改动：`App/ContentView.swift` 一行没碰，五行时间戳面板与状态徽章读的仍是原来那些 `@Published` 属性。
- 根包没有 `testTarget`，这五处的验证只有编译、冒烟与 grep，没有回归测试兜底。这是既有状态，不是本次引入的。
- 下次真要做历史曲线，`rounds` 要重新引入一次；代价是那时重新推导「保留多少轮、怎么通知界面」——按今天的代码，这个推导本身只有十几行。
- 收窄 `ProbeRound` 一并删掉了 `wallClock` 与三个 offset 字段。将来若要把逐轮记录喂给界面、或从日志文件回读成结构体，这些字段要各加回一行；它们的值在 `performRound` 里都是现成的局部量，所以代价是六行声明而不是重新设计。
- `Models.swift` 顶部的 `import Foundation` 随 `wallClock` 的移除失去了使用者。本轮没有动它：它不属于公开面，删未使用 import 是另一类清理，下次碰这个文件时顺手处理。
- 行号会继续漂：本记录里的位置是 2026-10-26 落地前的复算值，以 `grep` 为准，不以本文件为准。本记录也是全仓唯一还写着这些已删符号名的地方。
