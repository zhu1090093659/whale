# Agent Note: RemoteKitTests 的空基线与一次性夹具只留一份

Status: implemented

## Problem

`Remote/Tests/RemoteKitTests` 有 100 个文件、25723 行，全部编进同一个测试 target，而同一个模块里没有共享的线缆夹具：每个测试文件需要一条「会话已打开、什么都没有」的基线时，就在自己的文件里造一个私有 conformer：

```swift
private struct EmptyRows: SessionReadTransport {
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    .object(["lastSeq": .int(0), "turns": .array([])])
  }
}
```

这份正文（`JSONValue.object` 是字典，键序无关）曾有 4 份逐字相同（`CommandsTests`、`OutboxQueueTests`、`PushRegistrationTests` 各一个 `EmptyRows`，`TopicThreadTests` 那个叫 `EmptySnapshot`）。另有 3 份同形状加一个 `hasMore` 键（`SessionMenuAndAdminTests` 的 `EmptyAdminWire`、`SessionTitleReaskTests` 与 `WorkspaceAndCreateTests` 各一个 `EmptyWire`）。七个文件、四个不同的类型名、两种正文。

同一种「各写一遍」还在这两处：

- `scratchDefaults()` 4 份，逐字相同，只有 suite 前缀不同。
- 两张 pending card 的用例表各写一遍同一组夹具：`PendingCardPersistenceTests` 与 `PendingCardRetentionTests` 的 `question`、`approval`、`deliver` 两两逐字相同。

代价是改的时候一起改：空基线的形状一旦多一个字段（`hasMore` 就是这样长出来的），要同时改 7 个文件；漏掉一个，那条用例仍然绿，因为它用的是一份不再代表真实基线的字面量。这些重复合计约 75 行实现、11 份多余的声明，而 `make test` 全绿——没有任何门禁会指出它们。

## Decision

新增 [WireTestSupport.swift](../../../../ios/Tests/RemoteKitTests/WireTestSupport.swift)，与既有、0 个 `@Test` 的 [AccountTestSupport.swift](../../../../ios/Tests/RemoteKitTests/AccountTestSupport.swift) 并列，放四样东西：

- `struct EmptyBaseline: SessionReadTransport`，带 `var hasMore: Bool?`。`hasMore` 缺席与 `hasMore: false` 是两种宿主，各自由调用点显式写出：4 处构造 `EmptyBaseline()`，3 处构造 `EmptyBaseline(hasMore: false)`。
- `func scratchDefaults(_ prefix: String) -> UserDefaults`，前缀由调用点给出（`"commands"`、`"outbox"`、`"push"`、`"topicthread"`），拼出的 suite 名与改动前逐字相同。
- `func question(session:call:state:ask:)` 与 `func approval(id:session:summary:tool:)`，默认值 `"Which way?"`、`"run the tests"`、`"bash"` 逐字照抄。
- `@MainActor func deliver(_ store: SessionStore, seq: Int, _ topic: String, _ payload: JSONValue)`，因为 `SessionStore` 本身是 `@MainActor`。

七份空基线声明、四份 `scratchDefaults`、两张表各三份夹具都删掉了。pending card 的两个文件里，调用点一个字没改：共享夹具用的是同名自由函数，而类型自身的成员优先于文件作用域，所以别的文件里同名的私有 `question`（`QuestionCardStateTests`、`SessionActivityTests` 等）照旧解析到自己那份。

四个旧类型名统一成 `EmptyBaseline`：四处注释逐条读过，说的都是「这个用例需要一条空基线」，差别只有 `hasMore` 的有无，而那已经是显式参数。`Remote/Package.swift` 的 `testTarget` 用默认路径，新文件自动进 target，清单没改。

[TaskMessageTests](../../../../ios/Tests/RemoteKitTests/TaskMessageTests.swift) 里的 `TaskBaselineHost` 没动，也没有并入。它也返回同一句字面量，但它会拒绝 `session.snapshot` 以外的方法（`unknownMethod`），而且是个 actor——那是另一个夹具，不是这句话的第八份副本。

## Alternatives considered

- **全部并进一个 `TestSupport.swift`**：落选。账号夹具已经在 `AccountTestSupport.swift` 里，把账号、线缆、pending card 三类话题塞进一个文件，等于把三个互不相干的改动锁在同一条 diff 上；按话题各一个文件更小。
- **只合并 4 份 `scratchDefaults`**：落选。省十几行，但把最大的那 7 份空基线留在原地——那才是「形状一变改七处」的主账。
- **只合并两张 pending card 表的三份夹具**：落选。受益面只有两个文件，而空基线的问题横跨七个文件；两件都是同一类动作，合并做一次比做两次便宜。
- **保留四个旧类型名，各留一份**：落选。读遍四处注释也读不出语义差别，留四个名字只是把「为什么有四个」这个疑问留着。
- **把 `TaskBaselineHost` 也并进来**：落选。要并就得给共享结构加一个「拒哪些方法」的模式，等于把一条夹具改宽；或者去掉它拒绝未知方法的那条断言。两样都比留下一个文件多出来的东西更贵。
- **什么都不做，靠 review 抓重复**：落选。这批重复存在已久且 `make test` 一直是绿的，说明 review 没有在看它；判据得是能重复执行的 grep。

## Consequences

- 可重复执行的判据：`grep -rn 'func scratchDefaults' Remote/Tests` 只命中 `WireTestSupport.swift` 一处；`grep -rn 'struct EmptyRows\|struct EmptyWire\|struct EmptyAdminWire\|struct EmptySnapshot' Remote/Tests` 为 0。
- 空基线字面量 `.object(["lastSeq": .int(0), "turns": .array([])])` 在 `Remote/Tests` 还剩两处：`WireTestSupport.swift` 与 `TaskMessageTests` 的 `TaskBaselineHost`。后者是上面说的那另一个夹具，不算这份重复。
- 两种基线形状的差别没有被默认值吃掉：`EmptyBaseline()` 与 `EmptyBaseline(hasMore: false)` 在 7 个调用点上各自可见。`SnapshotSinceTests` 与 `SessionHistoryTests` 里钉三态的那几条用例因此仍然在测两种宿主。
- 夹具的默认值本身是契约的一部分：`question` 的 `"Which way?"`、`approval` 的 `"run the tests"` 与 `"bash"` 都是断言间接依赖的东西，搬迁是逐字照抄的。
- 两张 pending card 表上的 `@Test` 数量仍是 11 与 13，用例名一个字没改；改动只含声明删除与构造点改名。
- `scratchDefaults` 的前缀此后是调用点的字面量。新话题要自己的 suite，就在调用点写一个新前缀，而不是在共享函数里加分支。
- 这条改动不减少任何用例覆盖——它减少的是「同一句字面量被抄了几份」。若哪天某个文件确实需要另一种基线，那是给共享结构加显式参数的事，不是把它改宽。
