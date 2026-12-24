# Agent Note: Remote 流式热路径、内存上限与 SQLite/SwiftUI 开销优化

Status: implemented

## Problem

在 `Remote/` 全量代码库（基于基线 `c582cbb`）的运行时安全、流式热路径与维护性排查中，存在六类可实证问题：

1. **压缩帧解压无上限**：[Envelope.swift](../../../../ios/Sources/RemoteKit/Envelope.swift) 中 `Envelope.inflate(_:)` 对 binary 帧直接调用 `(data as NSData).decompressed(using: .zlib)`，先在内存中解压出完整缓冲区再交给 `Envelope.decode(_:)` 校验 `ProtocolV1.maxFrameBytes`（10 MiB）；恶意或损坏的高压缩比载荷（例如全零/重复字节）可先触发巨大内存分配。既有决定见 [2026-10-19-frame-compression-capability.md](2026-10-19-frame-compression-capability.md)。
2. **流式工具参数 O(K^2) 解码、重复 JSON 解析与死代码**：[TranscriptStreaming.swift](../../../../ios/Sources/RemoteKit/TranscriptStreaming.swift) 在 `applyToolCallDelta` 每次收到半截参数块时都构造 `Data` + `JSONDecoder().decode(JSONValue.self, ...)` 且丢弃解析结果，闭合后 [ToolPresenters.swift](../../../../ios/Sources/RemoteKit/ToolPresenters.swift) 中的 `ToolCallInput.args` 再按每次访问重新构造 `JSONDecoder`（`write`/`glob`/`search` 同一卡片里还会读两次 `input.args`；`read`/`readImage`/`write` 在 `meta` 已有路径和 diff hunk 时也会无谓解码 `arguments`）；[SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift) 上还残留无调用方的私有 `callCard(name:arguments:)`。既有批次合批机制见 [2026-10-19-streaming-batch-gate.md](2026-10-19-streaming-batch-gate.md)。
3. **每次视图刷新重复全量扫描与上下文重解析**：[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 每轮 `body` 求值都对整页转录执行 `UsageTotals.folded(from:)`、`TopicThreadAnchors.place(_:in:)`（[TopicThreadLedger.swift](../../../../ios/Sources/RemoteKit/TopicThreadLedger.swift) 在无线程时仍建全表 `rowBySeq`）与 `UISurfaceRowSource.orphanSurfaces(...)`（[UISurfaceCard.swift](../../../../ios/App/UISurfaceCard.swift) 在无活跃/记忆 surface 时仍全表 filter + map）；同时 `TranscriptRow` 在一条 `"user"` / `"user-approval"` 消息的一次 `body` 中最多触发 `InjectedContext.parse` 八次。
4. **转录缓存后台写竞态与 SQLite 清理泄漏/无索引**：[SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift) 中 `persistCache` 直接派发互不串联的 `Task.detached`，早期快照与后续翻页/回合结束落盘存在乱序覆盖风险；[TranscriptCache.swift](../../../../ios/Sources/RemoteKit/TranscriptCache.swift) 缺少 `savedAt` 索引，且 `prune(maxSessions:maxBytes:)` 在按字节淘汰循环中逐条 `prepare` 并可能因 `step` 抛错泄漏 `sqlite3_stmt`、缺少批量事务。
5. **正文切分与格式化器高频分配**：[ProseBlocks.swift](../../../../ios/Sources/RemoteKit/ProseBlocks.swift) 无 `\r\n` 时仍复制整串并将每行转成独立 `String`；[DSProseBlocksView.swift](../../../../ios/App/DSProseBlocksView.swift) 每次重建都重算未变化段落的 Foundation `AttributedString` 与 `ProseRun.paragraphs`；[WidgetCopy.swift](../../../../ios/Sources/RemoteKit/WidgetCopy.swift) 与 [WhaleCopy.swift](../../../../ios/Widgets/WhaleCopy.swift) 每次调用 `spokenDate` / `spelled` 都新建 ICU `RelativeDateTimeFormatter`。
6. **`RemoteKit` 库编译告警**：[BridgeClient.swift](../../../../ios/Sources/RemoteKit/BridgeClient.swift) 多余 `await`、[TeamHubStore.swift](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubStore.swift) 未消费 `write` 返回值、[TransportTiming.swift](../../../../ios/Sources/RemoteKit/TransportTiming.swift) `TransportMetricsDelegate` 缺少 `@unchecked Sendable`（成员已全部由 `NSLock` 保护）、[UsageFixture.swift](../../../../ios/Sources/RemoteKit/UsageFixture.swift) 未使用的 `shape` 绑定。

## Decision

按独立提交逐项落地修复并保留既有外部契约与线序语义：

- **流式有限解压**：在 [Envelope.swift](../../../../ios/Sources/RemoteKit/Envelope.swift) 改用 `Compression` 框架的流式 `compression_stream`（`COMPRESSION_ZLIB`），64 KiB 分块解码并以 `ProtocolV1.maxFrameBytes` 为硬上限，超限立即终止并返回与协议一致的 `EnvelopeError.tooLarge(bytes: ProtocolV1.maxFrameBytes + 1)`；在 [FrameDeflateTests.swift](../../../../ios/Tests/RemoteKitTests/FrameDeflateTests.swift) 补 10 MiB 边界与 20 MiB 高压缩载荷测试。
- **O(1) 结构预检与单次参数解码**：删除 `SessionStore` 死代码 `callCard`；在 [TranscriptStreaming.swift](../../../../ios/Sources/RemoteKit/TranscriptStreaming.swift) 增加零 `Data` 分配的 UTF-8 JSON 首尾及括号/字符串平衡预检，半截增量且 `toolName` 未变时不重复构造占位 `ToolCard`；参数完整时只解码一次并通过内部 `predecodedArgs` 传给 [ToolPresenters.swift](../../../../ios/Sources/RemoteKit/ToolPresenters.swift) 的 `ToolCallInput`（含 `arguments` 变更失效保护），并在 `read`/`readImage`/`write`/`glob`/`search` 消除多余或提前的 `input.args` 读取；在 [TranscriptStreamingTests.swift](../../../../ios/Tests/RemoteKitTests/TranscriptStreamingTests.swift) 增加带引号内花括号、晚到工具名与 `ToolCallInput` 变更失效的单测。
- **消除每帧 `O(rows)` 扫描与重复解析**：在 [SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift) 新增并随 `PageState` 维护 `public private(set) var transcriptUsage`（仅在整页替换/重置/头插历史时按 `UsageTotals.folded(from:)` 重算），[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 改为 O(1) 读取；`TopicThreadAnchors.place` 在 `threads.isEmpty` 时立即返回、只为 `targetSeqs` 建索引；`UISurfaceRowSource.orphanSurfaces` 先检查 `live` 与 `remembered` 集合，全空时提前返回 `[]`；`TranscriptRow` 在 `body` 中求值一次 `InjectedContext.parse` 与 `author` 后传入 `prose`/`metaLine`/`header`/`roleTag`；在 [TopicThreadTests.swift](../../../../ios/Tests/RemoteKitTests/TopicThreadTests.swift) 与 [ComposerDeltaTests.swift](../../../../ios/Tests/RemoteKitTests/ComposerDeltaTests.swift) 补单测验证。
- **缓存写串行与 SQLite `prune` 加索引批处理**：[SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift) 增加 `@ObservationIgnored private var transcriptWrite` 任务链（与现有 `cardWrite` 同构）及测试辅助 `flushTranscriptWrites()`；[TranscriptCache.swift](../../../../ios/Sources/RemoteKit/TranscriptCache.swift) 建立 `idx_transcript_savedAt` 索引，并让 `prune` 的字节淘汰在单次 `BEGIN IMMEDIATE ... COMMIT` 事务与单一复用 `sqlite3_prepare_v2` + `defer { sqlite3_finalize }` 内完成；在 [TranscriptCacheTests.swift](../../../../ios/Tests/RemoteKitTests/TranscriptCacheTests.swift) 补多会话按字节淘汰单测。
- **正文 `Substring` 切分、有界块缓存与共享格式化器**：[ProseBlocks.swift](../../../../ios/Sources/RemoteKit/ProseBlocks.swift) 仅在 `utf8.contains(0x0D)` 时做 `\r\n` 归一化并全程在 `Substring` 上切块，同时在 [ProseBlocksTests.swift](../../../../ios/Tests/RemoteKitTests/ProseBlocksTests.swift) 补 CRLF/LF 等价测试；[DSProseBlocksView.swift](../../../../ios/App/DSProseBlocksView.swift) 为整段和单个 `.proseRun` 加上界为 4 MiB / 64 KiB 单串阈值的 `NSCache`；[WidgetCopy.swift](../../../../ios/Sources/RemoteKit/WidgetCopy.swift) 提供 `NSLock` 保护的 `RelativeDateTimeFormatter` 公共缓存接口 `formatFullRelativeDate(_:relativeTo:locale:)` 并由 [WhaleCopy.swift](../../../../ios/Widgets/WhaleCopy.swift) 复用。
- **清除 `RemoteKit` 库编译告警**：分别在 `BridgeClient.swift`、`TeamHubStore.swift`、`TransportTiming.swift`、`UsageFixture.swift` 精确修复上述 4 处告警。

## Alternatives considered

- **只在 `Envelope.decode` 之前加 `data.count` 校验，保留 `(data as NSData).decompressed(using: .zlib)`**：无法拦截高压缩比（几十 KiB 压缩成 20 MiB+ 明文）的内存尖峰，不能防止 OOM。
- **用 `JSONSerialization` 替代 `JSONDecoder().decode(JSONValue.self, ...)`**：`JSONSerialization` 会把大整数转成 `Double`/`NSNumber`，破坏 `JSONValue` 已冻结的整数精度保证，因此保留 `JSONDecoder` 仅在结构预检通过后调用一次。**2026-11-23 更新**：这条结论已被 [Remote 二轮热路径](2026-11-23-remote-frame-decode-and-derived-state-hot-paths.md) 取代——实测整数字面在两条路线上都精确到 `Int64.max`，逐值等价由对照测试钉住，帧解码快 3.4 到 4.3 倍。
- **在 `SessionStore.applyStreamBatch` 每次流式增量时增量更新 `transcriptUsage`**：流式文本/工具增量本身不携带 `row.usage`，唯有整表快照/缓存/历史头插携带，放在 `PageState` 和全量变更点重算最简单且无增量状态漂移风险。
- **只靠 `NSCache` key 全串缓存 `DSProseBlocksView`**：流式输出时整串每帧都在变，必须同时保留按 `.proseRun` 块源码键的二级缓存才能命中前面已收口的段落。

## Consequences

- `make bench`（`RemoteKitBench` release 构建，Apple M5 / 16 GiB / macOS 27.0.1，3 轮独立运行取各自 7 样本中位数的中间值对比 `c582cbb` 基线）：
  - `stream-500-events` (`typical`, 1,000 行): `1.0213 ms` 降至 `0.2978 ms`（三轮 `0.3097 / 0.2920 / 0.2978 ms`，-70.8%）；`tail` (20,000 行): `5.3507 ms` 降至 `4.5020 ms`（三轮 `4.4999 / 4.5020 / 4.5146 ms`，-15.9%）。
  - `gated-500-events` (`typical`): `1.0106 ms` 降至 `0.2964 ms`（三轮 `0.3034 / 0.2933 / 0.2964 ms`，-70.7%）；`tail`: `5.3479 ms` 降至 `4.4805 ms`（三轮 `4.7196 / 4.4805 / 4.4562 ms`，-16.2%）。
  - `render` (`typical`): `3.1845 ms` 降至 `2.4438 ms`（三轮 `2.5167 / 2.3470 / 2.4438 ms`，-23.3%）；`tail`: `46.4612 ms` 对比三轮 `46.8005 / 46.4600 / 46.4631 ms` 基本持平。
- 无状态变更兼容代价：所有公开类型签名保持兼容（仅新增 `SessionStore.transcriptUsage` 只读属性与 `WidgetCopy.formatFullRelativeDate`）；未连接真机跑 UI 帧耗时（`make bench-ui` 未执行）。
