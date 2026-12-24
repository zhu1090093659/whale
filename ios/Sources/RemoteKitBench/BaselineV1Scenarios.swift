import Foundation
import RemoteKit

extension Scenarios {
  /// Baseline v1 · 7 expanded scenarios covering end-to-end decode+render,
  /// SQLite transcript cache roundtrip, LaunchCache board read, large streaming
  /// run_code deltas, derived flush, prose streaming growth, and 1k roster sections.
  static func baselineV1() -> [PathReport] {
    [
      decodeAndRenderE2E(),
      transcriptCacheRoundtrip(),
      launchCacheBoardRead(),
      streamLargeRunCodeDeltas(),
      transcriptDerivedFlush(),
      proseStreamingGrowth(),
      rosterSections1k(),
    ]
  }

  static func decodeAndRenderE2E() -> PathReport {
    var report = PathReport(
      title: "Baseline v1 · decode-and-render-e2e",
      userAction: "入站 session.snapshot 帧完整解码并渲染为 TranscriptItem 数组",
      workload: "entries = 规模 的 session.snapshot 线帧文本 -> Envelope.decode -> SnapshotRenderer.render",
      timedRegion: "Envelope.decode(frame) + SnapshotRenderer.render(payload)",
      excluded: "帧编码（prepare）、1 次 warm-up、聚合打印"
    )
    for scale in Scales.all {
      let frame = (try? Envelope.encode(.object([
        "t": .string("ev"),
        "seq": .int(1),
        "m": .string("session.snapshot"),
        "p": Fixtures.snapshotPayload(entryCount: scale.entries),
      ]))) ?? ""
      var lastRows = 0
      let measured = measure(prepare: { frame }) { text in
        if let decoded = try? Envelope.decode(text),
           case .event(_, _, let payload) = decoded {
          lastRows = SnapshotRenderer.render(payload).items.count
        }
      }
      report.series.append(Series(
        scenario: "decode-and-render-e2e",
        scale: scale.id,
        samples: measured.samples,
        notes: ["frameBytes=\(frame.utf8.count)", "rows=\(lastRows)"]
      ))
    }
    return report
  }

  static func transcriptCacheRoundtrip() -> PathReport {
    var report = PathReport(
      title: "Baseline v1 · transcript-cache-roundtrip",
      userAction: "会话转录写入 SQLite 缓存并完整读回",
      workload: "entries = 规模 渲染后的 TranscriptItem 数组在 SQLite WAL 缓存中 save + load",
      timedRegion: "TranscriptCache.save(_:) + TranscriptCache.load(sessionID:)",
      excluded: "目录与行构造（prepare）、1 次 warm-up、清理目录"
    )
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("whale-bench-tcache-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: dir) }

    for scale in Scales.all {
      let items = SnapshotRenderer.render(Fixtures.snapshotPayload(entryCount: scale.entries)).items
      let dbURL = dir.appendingPathComponent("cache-\(scale.id).sqlite")
      guard let cache = try? TranscriptCache(path: dbURL) else { continue }
      let cached = CachedTranscript(
        sessionID: "bench-\(scale.id)",
        lastSeq: scale.entries,
        marker: items.last?.id,
        hostUpdatedAt: 1_760_000_000_000,
        savedAt: 1_760_000_001_000,
        items: items
      )
      var loadedCount = 0
      let measured = measure(prepare: { (cache, cached) }) { state in
        try? state.0.save(state.1)
        loadedCount = (try? state.0.load(sessionID: state.1.sessionID))?.items.count ?? 0
      }
      let bytes = (try? cache.totalBytes()) ?? 0
      report.series.append(Series(
        scenario: "transcript-cache-roundtrip",
        scale: scale.id,
        samples: measured.samples,
        notes: ["rows=\(loadedCount)", "bytes=\(bytes)"]
      ))
    }
    return report
  }

  static func launchCacheBoardRead() -> PathReport {
    var report = PathReport(
      title: "Baseline v1 · launch-cache-board-read",
      userAction: "冷启动时从 LaunchCache 读取 300 张卡的任务板快照",
      workload: "已落盘的 300 张卡 board.json 经 LaunchCache.read(.board) 读回",
      timedRegion: "LaunchCache.read(.board)",
      excluded: "初始写入与临时目录管理（prepare）、1 次 warm-up"
    )
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("whale-bench-lcache-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    let cache = LaunchCache(directory: dir)
    let cards = Fixtures.boardCards(count: 300)
    let payload = Fixtures.boardBody(revision: 4_182, cards: cards)
    _ = cache.write(.board, payload: payload, rows: cards.count, token: "bench-base-4182")
    let bytes = cache.meta().entry(.board)?.bytes ?? 0

    var ok = false
    let measured = measure(prepare: { cache }) { c in
      ok = (c.read(.board) != nil)
    }
    report.auxiliary.append(Series(
      scenario: "launch-cache-board-read",
      scale: "300",
      samples: measured.samples,
      notes: ["cards=\(cards.count)", "bytes=\(bytes)", "ok=\(ok)"]
    ))
    return report
  }

  static func streamLargeRunCodeDeltas() -> PathReport {
    var report = PathReport(
      title: "Baseline v1 · stream-large-run-code-deltas",
      userAction: "一条 17 KB 的 run_code 工具调用以 200 段参数增量流式到达",
      workload: "1,000 行转录上对单个 run_code call 连续投喂 200 段 JSON argumentsDelta",
      timedRegion: "200 次 applyToolCallDelta 循环",
      excluded: "基础转录与分块构造（prepare）、1 次 warm-up"
    )
    let program = Fixtures.program(bytes: 17 * 1024)
    let fullArgs = (try? Envelope.encode(.object([
      "code": .string(program),
      "description": .string("Stream large run_code program"),
    ]))) ?? "{}"
    let chunks = Fixtures.splitUTF8(fullArgs, pieces: 200)
    let baseRows = Fixtures.transcriptRows(count: 1_000, trailingStreaming: true)

    let measured = measure(
      prepare: { baseRows },
      exercise: { rows in
        for chunk in chunks {
          rows.applyToolCallDelta(callID: "large-rc-1", name: "run_code", argumentsDelta: chunk)
        }
      }
    )
    let finalCard = measured.last.last?.card
    report.auxiliary.append(Series(
      scenario: "stream-large-run-code-deltas",
      scale: "200x17KB",
      samples: measured.samples,
      notes: [
        "chunks=\(chunks.count)",
        "argBytes=\(fullArgs.utf8.count)",
        "cardTitle=\(finalCard?.title ?? "-")",
      ]
    ))
    return report
  }

  static func transcriptDerivedFlush() -> PathReport {
    var report = PathReport(
      title: "Baseline v1 · transcript-derived-flush",
      userAction: "流式批次落地后重算转录派生索引（锚点 + 子代理未锚定线程）",
      workload: "规模 行转录上执行一次 TurnAnchors.anchors + ThreadAnchors.unanchored",
      timedRegion: "TurnAnchors.anchors(of:) + ThreadAnchors.unanchored(...)",
      excluded: "转录与线程构造（prepare）、1 次 warm-up"
    )
    for scale in Scales.all {
      let rows = Fixtures.transcriptRows(count: scale.entries, trailingStreaming: true)
      let threads = Fixtures.subagentThreads(for: rows)
      var anchorCount = 0
      var unanchoredCount = 0
      let measured = measure(
        prepare: { (rows: rows, threads: threads, cache: ThreadAnchors(), rev: UInt64(1)) },
        exercise: { state in
          anchorCount = TurnAnchors.anchors(of: state.rows).count
          unanchoredCount = state.cache.unanchored(state.threads, in: state.rows, revision: state.rev).count
        }
      )
      report.series.append(Series(
        scenario: "transcript-derived-flush",
        scale: scale.id,
        samples: measured.samples,
        notes: ["rows=\(rows.count)", "anchors=\(anchorCount)", "unanchored=\(unanchoredCount)"]
      ))
    }
    return report
  }

  static func proseStreamingGrowth() -> PathReport {
    var report = PathReport(
      title: "Baseline v1 · prose-streaming-growth",
      userAction: "长回答流式增长期间每批刷新调用 ProseBlocks.split 切分代码块与表格",
      workload: "100 步递增 Markdown（含段落、代码块、GFM 表格），终态约 16 KB",
      timedRegion: "100 次 ProseBlocks.split(_:) 循环",
      excluded: "增量前缀数组预构造（prepare）、1 次 warm-up"
    )
    let prefixes = Fixtures.proseGrowthSteps(steps: 100)
    var finalBlocks = 0
    let measured = measure(prepare: { prefixes }) { steps in
      for text in steps {
        finalBlocks = ProseBlocks.split(text).count
      }
    }
    report.auxiliary.append(Series(
      scenario: "prose-streaming-growth",
      scale: "100steps",
      samples: measured.samples,
      notes: [
        "steps=\(prefixes.count)",
        "finalBytes=\(prefixes.last?.utf8.count ?? 0)",
        "blocks=\(finalBlocks)",
      ]
    ))
    return report
  }

  static func rosterSections1k() -> PathReport {
    var report = PathReport(
      title: "Baseline v1 · roster-sections-1k",
      userAction: "1,000 条会话按工作区树分组、置顶并排序",
      workload: "1,000 条 RemoteSession，20 个工作区（含同名目录冲突）、父子链、置顶与标题表",
      timedRegion: "Roster.sections(_:query:) 一次调用",
      excluded: "会话列表与查询构造（prepare）、1 次 warm-up"
    )
    let (sessions, query) = Fixtures.roster1k()
    var sectionCount = 0
    var rowCount = 0
    let measured = measure(prepare: { (sessions, query) }) { state in
      let sections = Roster.sections(state.0, query: state.1)
      sectionCount = sections.count
      rowCount = sections.reduce(0) { $0 + $1.rows.count }
    }
    report.auxiliary.append(Series(
      scenario: "roster-sections-1k",
      scale: "1000",
      samples: measured.samples,
      notes: ["sessions=\(sessions.count)", "sections=\(sectionCount)", "rows=\(rowCount)"]
    ))
    return report
  }
}

extension Fixtures {
  static func splitUTF8(_ text: String, pieces: Int) -> [String] {
    guard pieces > 1 else { return [text] }
    let chars = Array(text)
    let step = max(1, (chars.count + pieces - 1) / pieces)
    var out: [String] = []
    out.reserveCapacity(pieces)
    var idx = 0
    while idx < chars.count {
      let end = min(chars.count, idx + step)
      out.append(String(chars[idx..<end]))
      idx = end
    }
    return out
  }

  static func proseGrowthSteps(steps: Int) -> [String] {
    var acc = ""
    var out: [String] = []
    out.reserveCapacity(steps)
    for i in 0..<steps {
      switch i % 5 {
      case 0:
        acc += "### Section \(i)\n\nThis paragraph summarizes the benchmark step \(i) with bilingual text 第\(i)段流式输出内容。\n\n"
      case 1:
        acc += "```swift\nfunc step\(i)(_ x: Int) -> Int {\n  return x &+ \(i)\n}\n```\n\n"
      case 2:
        acc += "| Metric | Value | Note |\n| --- | ---: | --- |\n| step | \(i) | ok |\n| bytes | \(acc.utf8.count) | growing |\n\n"
      default:
        acc += "- Item \(i): incremental prose line appended during streaming reply.\n"
      }
      out.append(acc)
    }
    return out
  }

  static func roster1k() -> ([RemoteSession], RosterQuery) {
    let workspaces = (0..<20).map { i -> String in
      let leaf = i < 4 ? "app" : "project-\(i)"
      return "/Users/zcl/code/org-\(i % 5)/\(leaf)"
    }
    var sessions: [RemoteSession] = []
    sessions.reserveCapacity(1_000)
    var names: [String: String] = [:]
    var pinned: [String] = []
    for i in 0..<1_000 {
      let id = String(format: "sess-%04d", i)
      let ws = i % 25 == 0 ? nil : workspaces[i % workspaces.count]
      let parent: String? = (i % 5 != 0 && i >= 1) ? String(format: "sess-%04d", i - (i % 5)) : nil
      let isSub = parent != nil && (i % 2 == 0)
      sessions.append(RemoteSession(
        id: id,
        title: i % 3 == 0 ? "Session title \(i)" : "",
        updatedAt: Double(1_760_000_000_000 + (i * 137) % 100_000),
        agentRunning: i % 17 == 0,
        cwd: ws,
        parentSessionId: parent,
        origin: isSub ? "subagent" : nil,
        blank: i % 40 == 0,
        archived: i % 97 == 0
      ))
      if i % 4 == 0 { names[id] = "Named session \(i)" }
      if i % 80 == 0 { pinned.append(id) }
    }
    let query = RosterQuery(
      needle: "",
      runningOnly: false,
      filters: RosterFilters(hideBlank: true, hideSubagent: false),
      grouping: .workspaceTree,
      ordering: .recent,
      manualOrder: [],
      names: names,
      pinned: pinned
    )
    return (sessions, query)
  }
}
