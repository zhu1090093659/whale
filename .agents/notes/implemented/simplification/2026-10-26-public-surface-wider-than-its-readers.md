# Agent Note: RemoteKit 的 public 面收窄到它的读者

Status: implemented

## Problem

RemoteKit 是一个 library product（[Package.swift](../../../../ios/Package.swift)），它的 `public` 就是 App 与三个扩展能用到的全部接口。但有一批成员在七个可能读者（App / Widgets / ShareExtension / UITests / RemoteKitBench / Tests，加上库内其它文件）里都没有读者：有的只被声明它的那个文件自己调用，有的连库里都没有第二次出现。

代价不是编译时间，是判断成本。一个 `public func` 在 Swift 里默认被读成「这是给外面用的入口」，于是每次读到这里都要确认一次「谁在调它」，答案是「只有上面那个 `toggleThread`」。注释也跟着漂：[OriginFailover.swift](../../../../ios/Sources/RemoteKit/OriginFailover.swift) 的 `primary` / `.backup` 自述是「Kept as the older name for the same shape」——迁移做完了，旧名字没删。

落地前的复算（`grep -rn --include=*.swift '<名字>' Remote`，命中数即行数）：

| 候选 | 落地前命中 | 命中在哪 | 落地处理 |
|---|---|---|---|
| `OriginFailover.primary` | 1 | 只有声明本身 | 删 |
| `OriginFailover.backup` | 1 | 只有声明本身 | 删 |
| `SessionAdminOutcome.didSucceed` | 1 | 只有声明本身 | 删 |
| `TopicThreadLedger.remove(id:)` | 1 | 只有声明本身 | 删 |
| `SessionStore.openSessionRow` | 2 | 声明 ＋ 同文件 `openSessionProvenance` | 收成 internal |
| `SessionStore.loadComposerControls()` | 2 | 声明 ＋ 同文件一处调用 | 收成 internal |
| `SessionStore.refreshWorkspaces()` | 4 | 声明 ＋ 同文件三处调用 | 收成 internal |
| `SessionStore.expandThread(childID:)` | 4 | 声明 ＋ `toggleThread` ＋ 一处内部调用 ＋ 一处注释 | 收成 internal |
| `SessionStore.collapseThread(childID:)` | 2 | 声明 ＋ `toggleThread` 里一处 | 收成 internal |
| `SessionActivityAttributes.ContentState` | 1 | 只有声明本身 | **不删**，见 Decision 第 4 条 |

没有第三方扩展路径需要考虑：这份包只被 `Whale.xcodeproj` 以本地包方式依赖，仓外没有消费者，所以「public 可能是给未来外部用的」在这里不成立——真要有外部读者，那是一次新的发布决定，不是今天这份面。

## Decision

1. 删除 `OriginFailover.primary` 与 `OriginFailover.backup`（[OriginFailover.swift](../../../../ios/Sources/RemoteKit/OriginFailover.swift)）。同一形状的真名一直是 `relay` 与 `lan`，两个旧名字连库内都没有第二次出现。
2. 删除 `SessionAdminOutcome.didSucceed`（[SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift)）。要判断成功，直接比较 `== .done` 即可，语义没有损失。
3. 删除 `TopicThreadLedger.remove(id:)`（[TopicThreadLedger.swift](../../../../ios/Sources/RemoteKit/TopicThreadLedger.swift)）。这一项不在原提案里：`forgetTopicThread(id:)` 被删掉之后它是那条路径上唯一的入口，落地前复算全仓只剩声明一行。
4. `SessionActivityAttributes.ContentState` **保留**。原提案把它列为「连库内都没有读者」，复算后被推翻：它不是调用点，是 ActivityKit 的协议见证。iPhoneOS SDK 的 `ActivityKit.swiftinterface` 写着 `public protocol ActivityAttributes { associatedtype ContentState: Decodable, Encodable, Hashable }`，而全仓唯一给它赋值的地方就是这个 `public typealias`（[SessionActivity.swift](../../../../ios/Sources/RemoteKit/SessionActivity.swift)）。Swift 不会替人推断 associatedtype，最小探针即可证实：`protocol P { associatedtype S: Hashable }; struct A: Hashable {}; extension A: P {}` 报 `error: type 'A' does not conform to protocol 'P'` 与 `note: protocol requires nested type 'S'`。删掉只会在 iOS 构建上炸，而 `swift test` 抓不到——那块在 `#if os(iOS)` 里，macOS 上根本不编译它，「删掉 + swift test 绿」是一种假绿。声明旁因此补了四行注释写明它是协议见证、读者是编译器而不是仓内调用点。
5. 五个成员 `public` → `internal`（均只被库内调用）：`openSessionRow`、`loadComposerControls()`、`refreshWorkspaces()`、`expandThread(childID:)`、`collapseThread(childID:)`。`Remote/Tests` 全部用 `@testable import RemoteKit`，`internal` 对它们可见，测试不受影响。
6. `toggleThread(childID:)` 保持 `public`：它有 App 侧真实读者（[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift)），线程的开关只走它这一个入口，所以 `expandThread` / `collapseThread` 收窄后屏幕行为不变。

提案还有一处类型名写错，本轮按复算更正：`didSucceed` 挂在 `SessionAdminOutcome` 上，不在 `SessionCreateOutcome` 上；后者本来就没有这个成员。

## Alternatives considered

- **全部保留，只在注释里标明「库内用」**：落选。注释不参与编译，也没有门禁会检查它；而这批成员里有几个的注释今天已经在说别的事（例如 `primary` 的那句「older name」），说明文档式的自我约束在这里已经失效过一次。
- **只删不碰 `public` 收窄**：落选。删除是一次没有争议的清理，但它只覆盖了这批判成员里最没有争议的部分；把五个「只被自己调」的留在 public 面上，下一次读到这里仍要做同样的确认。
- **把删除项也收窄而不删**：落选。`primary`、`backup`、`didSucceed`、`remove(id:)` 连库内都没有读者，收窄只是把一个死名字换个可见性再留一版，不如删掉。
- **把 `ContentState` 的 `typealias` 挪进 `SessionActivityAttributes` 的 struct 体、或挪到 `#if os(iOS)` 之外**：落选。挪进 struct 体不改变它是协议见证这件事；挪到宏之外则把一个 ActivityKit 才有的协议名塞进那个文件刻意保持可移植的上半部分，与那里「Everything above this line stays unconditional」的约定相反。
- **给 RemoteKit 加一个「公开 API 清单」文档来记录哪些是刻意公开的**：落选。那会新增一份必须与代码同步的手写清单，而本仓已经有 `public` 这个机制本身；要表达的「这个不能收窄」应当由一条注释写在声明旁，不需要第二份清单。

## Consequences

- 验收事实（2026-10-26 实跑）：`git grep -n -E 'ContentState|\.primary\b|\.backup\b|didSucceed|remove\(id:' -- Remote/` 只剩 `SessionActivity.swift` 的那行 `public typealias ContentState`——四个删除项计数为 0，保留项按上面的理由留着一处；`.primary` / `.backup` 的同名干扰项（SwiftUI 的 `foregroundStyle(.primary)`、`DSActionButton` 的 `role: .primary`）在本次复算范围内本来就没有命中，用 `git grep`（只看受版本控制的源文件）与 `--exclude-dir=build` 两条口径都已排掉。
- 五个收窄成员在 `Remote/App`、`Remote/Widgets`、`Remote/ShareExtension`、`Remote/UITests`、`Remote/Sources/RemoteKitBench` 下命中计数为 0（收窄前后都实测过）。
- 收窄是不可逆的方向性决定：`RemoteKitBench` 从此无法直接驱动这五个成员。若将来要测「开一个线程」的开销，只能走 `toggleThread`——它仍是 `public`，覆盖的是同一次开/关，因此这是可接受的损失。
- 若哪天要发布 RemoteKit 给仓外使用，这些成员会成为「曾经公开过」的兼容债务；今天没有发布决定，所以这条只是记录，不是现在要解决的问题。
- 这一轮最值得记住的教训不是删了什么，而是判据的边界：`grep` 命中数判不了协议见证、`@objc` selector、动态派发，也判不了 `#if os(...)` 分支里的声明。`ContentState` 的命中数就是 1，和四个真死名字一模一样，差别只在编译器知道它在被谁读。这类候选以后必须补一次「谁在编译期读它」的判断，不能只数命中。
- 本记录里的行号会继续漂，位置以 `grep` 为准，不以本文件为准。
