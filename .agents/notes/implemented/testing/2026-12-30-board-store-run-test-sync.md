# Agent Note: BoardStore run 测试按请求到达与完成边界同步

Status: implemented

## Problem

`origin/main` 快照 `44cebd8` 在 `workflow_dispatch` 重跑 `P2P verification`（run `52660518817`）时，主 `ios`（`macos-26-intel`）的 `swift test --no-parallel` 执行了全部 1060 个测试（22.051s，无挂起），唯一失败为 `BoardStoreTests.swift` 的 `optimisticApplyRollbackDeleteLaunchAndConcurrency()` 第 65 行断言：期望 `(true, 4, true, "run", 36, "t1")` 不相等，随后 `Verification gate` 因 `ios` 失败退出 1（`ios-fallback` 按设计只在主 `ios` 未拿到 runner 被取消时触发，本次正确跳过）。

根因是测试自身的同步点错位，而非产品逻辑回归：

- `BoardStore.apply` 在入队时同步置 `applying = true`，实际发送请求由另行派发的 `Task { @MainActor in await self.drainWrites() }` 执行（[BoardStore.swift](../../../../ios/Sources/RemoteKit/BoardStore.swift)）。原测试 `await boardWait { s5.applying }` 只等「入队」，没等 `transport.applyBoard` 被调用。
- 紧接着 `await f5.release()` 与 `let cmd = await f5.applied.first` 是两次到 `FakeBoardTransport` actor 的跳转，在慢速 Intel runner 上可能先于 `drainWrites` 的 `applyBoard` 完成；此时 `applied` 仍为空，局部常量 `cmd` 被定格为 `nil`。
- 随后第 65 行 `await w5.value` 期间，`applyBoard` 才执行并 append `applied`、`adopt` 更新 `revision = 4`，`board.apply run ... -> revision 4` 日志（`02:18:44.259657`）先于断言失败记录（`02:18:44.260050`）打出；此时 `s5.revision`、`hasOpenExecution`、`w5.value` 均已正确，唯独提前定格的 `cmd` 仍为 `nil`，导致后三项断言为 `(nil, nil, nil)`。

## Decision

只改 [BoardStoreTests.swift](../../../../ios/Tests/RemoteKitTests/BoardStoreTests.swift) 中 `.run` 子用例的同步顺序，不改 `BoardStore` 产品代码、不放宽断言值：

1. 等待条件改为 `await boardWait { await f5.applyCalls == 1 }`（与同文件 `snapshotCalls` 等待写法一致；`applyCalls` 在 `FakeBoardTransport.applyBoard` 中先于 `gate()` 自增），确保命令已到达 transport、`applied` 已记录后再断言在途 `hasOpenExecution == false` 并 `release()`。
2. 先 `let ok = await w5.value` 单独 `await` 写操作完整结束，再读取 `let cmd = await f5.applied.first` 与 `s5` 状态，使最终 `#expect` 全部为同步表达式，彻底消除混合 `await` 元组的求值顺序依赖。

## Alternatives considered

- **在 CI 上直接重跑失败 job 赌不命中窗口**：Intel runner 上该窗口会反复出现，不能解决 `origin/main` 推送触发的稳定性问题。
- **把 `applying` 的置位挪到 `drainWrites` 内部或改 `BoardStore.apply` 串行语义**：`applying` 表示「有排队或在途写操作」是 UI 绑定语义（且第 40 行并发测试断言入队后 `applying == true`），改产品行为会影响真实交互，属于把测试竞态转嫁成产品改动。

## Consequences

- 该子用例只在请求确实发出后放行回复，并在写操作结束后读取最终快照与已发命令；断言语义（在途不伪造 open execution、回复后采用 revision 4 快照、命令字段正确）完全保留。
- 本机验证遵循硬约束只跑 iOS 测试与 `make structure` 等离线门禁，不运行 Android Gradle 任务。
