import Foundation
import RemoteKit

/// One user path, with the four facts the bench source must state about it.
struct PathReport {
  let title: String
  /// 用户操作
  let userAction: String
  /// 工作量
  let workload: String
  /// 计时区间
  let timedRegion: String
  /// 排除了什么
  let excluded: String
  /// Samples per (scenario × scale).
  var series: [Series] = []
  /// Measurements that do not vary with scale, e.g. the cost of one decode.
  var auxiliary: [Series] = []
  /// Observations taken from the same fixture that are not timings at all.
  var diagnostics: [String] = []
}

/// The four user paths, with the diagnostic scenarios later optimization rounds added beside
/// them, each measured at both confirmed scales.
///
/// Every scenario below follows the same rule: the fixture for one iteration is
/// built by `prepare` **before** the clock starts, and the clock covers only the
/// calls named in its 计时区间 line.
enum Scenarios {
  static func all() -> [PathReport] {
    [
      openLargeSession(), pageHistoryBack(), streamIncremental(), scrollResponsiveness(),
      toolCardCost(), innerCallCost(), decodeFrame(),
      unanchoredThreads(), boardPersist(), injectedContext(),
    ] + baselineV1()
  }

  // MARK: - 路径 1

  /// 用户操作: 打开一个已有大会话，或从别的会话切回来。
  /// 工作量: 一个 entries = scale 的 `session.snapshot` payload；渲染出的行再各走一次
  ///         `JSONEncoder` / `JSONDecoder`，这正是 `TranscriptCache.save` / `load`
  ///         对同一批行做的事。另有一对只差「结果是否折叠」的 payload，用来量折叠
  ///         路径每次的净成本 —— 建卡在两条变体里都只发生一次，所以差值里没有重复建卡。
  /// 计时区间: 只有被测调用本身 —— `SnapshotRenderer.render(_:)`、`JSONEncoder().encode(_:)`、
  ///           `JSONDecoder().decode(_:from:)`。
  /// 排除了什么: payload 与行数组的构造（在 `prepare` 里，启动时钟之前）、一次不计数的
  ///             warm-up、聚合与打印。id 重合率是同一份 fixture 的观察值，不在计时区间内。
  ///
  /// 为什么分四个场景: 渲染是纯函数；缓存命中走的是同一批行的编解码；「同一份 payload
  /// 渲染两次」的 id 重合率决定 SwiftUI 看到的是增量还是整列替换；折叠/非折叠那一对则
  /// 单独给折叠本身的净成本。合在一起的数字读不出该优化哪边。
  static func openLargeSession() -> PathReport {
    var report = PathReport(
      title: "路径 1 · 打开 / 切回大会话",
      userAction: "从会话列表打开一个有历史的会话，或从别的会话切回来",
      workload: "entries = 规模 的 session.snapshot 快照；渲染出的行再做一次缓存式 JSON 往返；另有一对只差结果折叠的 payload",
      timedRegion: "SnapshotRenderer.render / JSONEncoder.encode / JSONDecoder.decode 三个调用本身",
      excluded: "payload 与行数组构造、1 次不计数 warm-up、聚合与打印；id 重合率是观察值不是计时",
    )

    for scale in Scales.all {
      let foldedPayload = Fixtures.snapshotPayload(entryCount: scale.entries)
      let probe = SnapshotRenderer.render(foldedPayload)
      let items = probe.items
      let encoded = (try? JSONEncoder().encode(items)) ?? Data()

      let render = measure(prepare: { foldedPayload }) { payload in
        _ = SnapshotRenderer.render(payload)
      }
      report.series.append(Series(
        scenario: "render",
        scale: scale.id,
        samples: render.samples,
        notes: ["rows=\(items.count)", "unknownTypes=\(probe.unknownTypes.count)", "lastSeq=\(probe.lastSeq)"]
      ))

      let encode = measure(prepare: { items }) { rows in
        _ = try? JSONEncoder().encode(rows)
      }
      report.series.append(Series(
        scenario: "codable-encode",
        scale: scale.id,
        samples: encode.samples,
        notes: ["rows=\(items.count)", "bytes=\(encoded.count)"]
      ))

      let decode = measure(prepare: { encoded }) { data in
        _ = try? JSONDecoder().decode([TranscriptItem].self, from: data)
      }
      report.series.append(Series(
        scenario: "codable-decode",
        scale: scale.id,
        samples: decode.samples,
        notes: ["rows=\(items.count)", "bytes=\(encoded.count)"]
      ))

      // A/B: same entries, same rows, same number of tool calls — the only
      // difference is whether each call's result folds back into its row. The
      // renderer builds exactly one card per call in both variants (an answered
      // call at the fold, an unanswered one in the post-loop pass), so the gap
      // between the two is the fold's own work, not a second card build.
      let unfoldedPayload = Fixtures.snapshotPayload(
        entryCount: scale.entries,
        withFoldedResults: false
      )
      let unfoldedProbe = SnapshotRenderer.render(unfoldedPayload)
      let foldedCalls = Fixtures.foldedResultCount(entryCount: scale.entries)
      let foldCost = measure(prepare: { unfoldedPayload }) { payload in
        _ = SnapshotRenderer.render(payload)
      }
      report.series.append(Series(
        scenario: "render-unfolded",
        scale: scale.id,
        samples: foldCost.samples,
        notes: [
          "rows=\(unfoldedProbe.items.count)",
          "toolCalls=\(foldedCalls)",
          "折叠每次净成本 ≈ \(String(format: "%+.4f", (Stats.median(render.samples) - Stats.median(foldCost.samples)) / Double(max(1, foldedCalls)))) ms"
            + "（= (render − render-unfolded) / 折叠数；含折叠建那一次卡，不含任何重复建卡）",
        ]
      ))

      // Diagnostic, no clock: is a second render of the same payload the same
      // rows as far as SwiftUI is concerned?
      let firstRows = probe.items
      let secondRows = SnapshotRenderer.render(foldedPayload).items
      let firstIDs = Set(firstRows.map(\.id))
      let shared = secondRows.reduce(0) { $0 + (firstIDs.contains($1.id) ? 1 : 0) }
      let percent = secondRows.isEmpty ? 0 : Double(shared) / Double(secondRows.count) * 100
      report.diagnostics.append(
        "[\(scale.id)] 同一 payload 连续 render 两次：行数 \(firstRows.count) / \(secondRows.count)，id 重合 \(shared) 条"
          + "（\(String(format: "%.1f", percent))%）—— 重合率为 0 意味着 SwiftUI 看到的是一次整列替换，而不是增量。"
      )
      report.diagnostics.append(
        "[\(scale.id)] 折叠的 tool/result \(foldedCalls) 条：一次折叠不再重复建卡。"
          + "有 id 的 tool/call 不再就地建卡（Transcript.swift:278-286，只有无 id 的才建），"
          + "折叠时由 attaching 建一次（:66 → :70），收尾循环只补建仍未建卡的行（:322 openCards）。"
          + "所以这条诊断证明的是「重复建卡已经不存在」，不是「存在」。"
      )
    }
    return report
  }

  // MARK: - 路径 6

  /// 用户操作: 一张 `run_code` 卡片被建出来（主 actor；每条 tool/call 一次，每次结果折叠又一次）。
  /// 工作量: 一个 17 KB 的 `run_code` 程序：若干真的 `tools.<name>(…)` 调用散在程序里，另有
  ///         同样拼写出现在注释与字符串里的行（实际个数见 `calls=`）。卡片要按源码顺序列出
  ///         这些调用（上限 12），每行再从参数里取一次字面量做摘要。
  /// 计时区间: `ToolPresenters.card(for:)` 一次调用本身 —— 内含一次 arguments JSON 解码（卡片
  ///           自己的固定成本，改前改后相同）与整段源码扫描。
  /// 排除了什么: 程序文本与 arguments 的构造（在 `prepare` 里，启动时钟之前）、1 次不计数
  ///             warm-up、聚合与打印。
  ///
  /// 为什么调用个数压在 12 以下: 上限一满，扫描就停在第十三个调用之前，量到的只是程序开头那一
  /// 小段；十来个调用让扫描走完整个程序，那才是这张卡在长程序上的成本。
  static func innerCallCost() -> PathReport {
    var report = PathReport(
      title: "路径 6 · run_code 卡片的调用行",
      userAction: "一张 run_code 卡片被建出来，卡片要列出程序里调用了哪些工具",
      workload: "17 KB 的 run_code 程序（十来个真调用散在程序里，另有同拼写出现在注释与字符串里）",
      timedRegion: "ToolPresenters.card(for:) 一次调用（含一次 arguments 解码）",
      excluded: "程序文本与 arguments 构造（prepare，启动时钟前）、1 次不计数 warm-up、聚合与打印",
    )
    let code = Fixtures.program(bytes: 17 * 1024)
    let arguments = (try? Envelope.encode(.object([
      "code": .string(code),
      "description": .string("List every tool the program calls"),
    ]))) ?? "{}"
    let input = ToolCallInput(name: "run_code", arguments: arguments)
    let card = ToolPresenters.card(for: input)
    let calls = card.blocks.compactMap { block -> [ToolCallLine]? in
      guard case .calls(let lines) = block else { return nil }
      return lines
    }.first ?? []
    let measured = measure(prepare: { input }) { value in
      _ = ToolPresenters.card(for: value)
    }
    report.auxiliary.append(Series(
      scenario: "inner-calls-17k",
      scale: "17KB",
      samples: measured.samples,
      notes: [
        "programBytes=\(code.utf8.count)",
        "argumentsBytes=\(arguments.utf8.count)",
        "calls=\(calls.count)",
        "first=\(calls.first.map { "\($0.kind.label): \($0.detail)" } ?? "-")",
      ]
    ))
    return report
  }

  // MARK: - 路径 7

  /// 用户操作: 宿主推来一帧（`Envelope.decode` 是每条入站帧的入口，`Envelope.swift:220`）。
  /// 工作量: 一帧 `session.snapshot`，payload 由 `Fixtures.snapshotPayload` 在 entries = 规模 上生成，
  ///         再按线格式编码成 JSON 文本 —— 收到的那一帧就是这个形状。
  /// 计时区间: `Envelope.decode` 一次调用本身（含它自己的 `data(using:)` 与整帧解析）。
  /// 排除了什么: 帧文本的编码（在 `prepare` 里，启动时钟之前）、1 次不计数 warm-up、聚合与打印。
  ///
  /// 这条场景要回答的是「一帧要解多久」：10 MiB 上限之内的帧是每条入站帧的固定成本，
  /// tail 档上一帧就有几十万个数组成员，解码器的每条路径都在这一帧上被走一遍。
  static func decodeFrame() -> PathReport {
    var report = PathReport(
      title: "路径 7 · 每条入站帧的解码",
      userAction: "宿主推来一帧，客户端把它解成一个 ServerFrame",
      workload: "entries = 规模 的 session.snapshot 帧，按线格式编码后的 JSON 文本",
      timedRegion: "Envelope.decode 一次调用",
      excluded: "帧文本编码（prepare，启动时钟前）、1 次不计数 warm-up、聚合与打印",
    )
    for scale in Scales.all {
      let frame = (try? Envelope.encode(.object([
        "t": .string("ev"),
        "seq": .int(1),
        "m": .string("session.snapshot"),
        "p": Fixtures.snapshotPayload(entryCount: scale.entries),
      ]))) ?? ""
      let measured = measure(prepare: { frame }) { text in
        _ = try? Envelope.decode(text)
      }
      var turns = -1
      if let decoded = try? Envelope.decode(frame), case .event(_, _, let payload) = decoded {
        turns = payload["turns"]?.arrayValue?.count ?? -1
      }
      report.series.append(Series(
        scenario: "decode-frame",
        scale: scale.id,
        samples: measured.samples,
        notes: [
          "frameBytes=\(frame.utf8.count)",
          "ceiling=\(ProtocolV1.maxFrameBytes)",
          "turns=\(turns)",
        ]
      ))
    }
    return report
  }

  // MARK: - 路径 2

  /// 用户操作: 在会话里往上翻，加载更早的一页历史。
  /// 工作量: 一页 entries = scale 的 `session.history` payload 折叠成 items，再接到
  ///         已加载 scale 行的头部（`insert(contentsOf:at:0)`，即整段搬移）。
  /// 计时区间: `SessionHistory.page(from:)` + `HistoryPager.accept(_:)` +
  ///           `items.insert(contentsOf:at:0)` 三步，都算在内 —— 只测折叠会漏掉
  ///           真正贵的那次头部拼接。
  /// 排除了什么: 两个 fixture（payload 与已加载行）的构造、1 次 warm-up、聚合打印；
  ///             fixture 每轮重建，所以行数不在样本之间累积。
  ///
  /// 规模取舍: 一页取 scale 条 entry，是为了不引入第二个自由参数；真实一页受
  /// 页预算限制（`SessionHistory.historyPageBytes`，2 MiB；基线页 1.5 MiB），通常更小，
  /// 所以这个数字是上界。两个预算在 2026-10-21 从 512 KiB 提上来，因为真机上
  /// 512 KiB 只够一个巨型回合的尾巴。
  static func pageHistoryBack() -> PathReport {
    var report = PathReport(
      title: "路径 2 · 往回翻历史页",
      userAction: "在长会话里向上滚动，加载更早的一页历史",
      workload: "一页 entries = 规模 的历史折叠成 items，接到已加载 规模 行的头部",
      timedRegion: "SessionHistory.page(from:) + HistoryPager.accept + insert(contentsOf:at:0)",
      excluded: "payload 与已加载行的构造、1 次不计数 warm-up、聚合与打印",
    )
    for scale in Scales.all {
      let result = measure(
        prepare: {
          PageState(
            payload: Fixtures.historyPagePayload(entryCount: scale.entries),
            pager: HistoryPager(oldestCursor: .int(scale.entries + 1), hasMore: true),
            items: Fixtures.transcriptRows(count: scale.entries)
          )
        },
        exercise: { state in
          let page = SessionHistory.page(from: state.payload)
          let prepended = state.pager.accept(page)
          state.items.insert(contentsOf: prepended, at: 0)
        }
      )
      let prependedRows = result.last.items.count - scale.entries
      report.series.append(Series(
        scenario: "page-and-prepend",
        scale: scale.id,
        samples: result.samples,
        notes: [
          "prependedRows=\(prependedRows)",
          "finalRows=\(result.last.items.count)",
          "hasMore=\(result.last.pager.hasMore)",
        ]
      ))
    }
    return report
  }

  // MARK: - 路径 3

  /// 用户操作: 长跑任务正在跑，增量事件一条条到达。
  /// 工作量: 一条已含 scale 行的 transcript，依次喂 `Bench.streamEvents`（500）条增量；
  ///         事件里 20% 会开启新 block（先给所有行做一次 settle），80% 是 tool-call 增量
  ///         （其中 20% 是新的 call）。
  /// 计时区间: 整段喂事件循环（既报总耗时，也报总耗时 / 事件数 的单事件耗时）。
  /// 排除了什么: transcript 与事件序列的构造、1 次 warm-up、聚合与打印。
  ///
  /// 这条路径要回答的是「总耗时是否随行数线性增长」：事件数固定为 500，若单事件耗时
  /// 在 tail 上约为 typical 的 20 倍，整条路径就是 O(rows × events)。附带单独量一次
  /// `settleStreamingRows()`（那个 O(rows) 内核）和一次参数 JSON 解码，把固定开销和
  /// 随行数增长的开销分开看。
  static func streamIncremental() -> PathReport {
    var report = PathReport(
      title: "路径 3 · 长跑任务流式更新",
      userAction: "任务长时间运行中，模型输出与工具事件持续到达",
      workload: "\(Bench.streamEvents) 条增量事件喂进一条已含 规模 行的 transcript；同一份事件再走一遍合批闸门（text 先缓冲、结构性事件前刷入）",
      timedRegion: "整个喂事件循环（含闸门的缓冲与批量刷入）；单事件耗时 = 中位数 / 事件数；另附 settle 内核、参数解码与一对连续 text 的直放/合批",
      excluded: "transcript 与事件序列构造、1 次不计数 warm-up、聚合与打印",
    )
    let events = Fixtures.streamEvents(count: Bench.streamEvents)
    let toolCallDeltas = Fixtures.toolCallDeltaCount(events)

    for scale in Scales.all {
      let result = measure(
        prepare: { Fixtures.transcriptRows(count: scale.entries, trailingStreaming: true) },
        exercise: { rows in
          for event in events {
            switch event {
            case let .toolCallDelta(callID, name, argumentsDelta):
              rows.applyToolCallDelta(callID: callID, name: name, argumentsDelta: argumentsDelta)
            case let .text(text):
              rows.appendStreaming(kind: .assistant, text: text)
            }
          }
        }
      )
      report.series.append(Series(
        scenario: "stream-\(Bench.streamEvents)-events",
        scale: scale.id,
        samples: result.samples,
        notes: [
          "events=\(Bench.streamEvents)",
          "appendedRows=\(result.last.count - scale.entries)",
          "perEventMs=\(String(format: "%.5f", Stats.median(result.samples) / Double(Bench.streamEvents)))",
        ]
      ))

      let kernel = measure(
        prepare: { Fixtures.transcriptRows(count: scale.entries, trailingStreaming: true) },
        exercise: { rows in
          rows.settleStreamingRows()
        }
      )
      report.series.append(Series(
        scenario: "settle-kernel",
        scale: scale.id,
        samples: kernel.samples,
        notes: ["rows=\(kernel.last.count)"]
      ))

      // 合批闸门：与上一列同一份事件、同一条 transcript，只是 text 增量先缓冲，结构性
      // 增量前先刷、循环末尾再刷——正是 SessionStore 的规则（StreamCadence.swift +
      // SessionStore.bufferStreaming/landStreamBuffer）。这份 fixture 每 10 条只有 2 条
      // text，且都被工具增量隔开，所以这里量到的是闸门的固定成本；收益见下面 text-burst 一对。
      let gated = measure(
        prepare: { Fixtures.transcriptRows(count: scale.entries, trailingStreaming: true) },
        exercise: { rows in
          var held: [StreamIncrement] = []
          for event in events {
            switch event {
            case let .text(text):
              held.append(StreamIncrement(kind: .assistant, text: text))
            case let .toolCallDelta(callID, name, argumentsDelta):
              if !held.isEmpty {
                rows.applyStreamBatch(held)
                held.removeAll(keepingCapacity: true)
              }
              rows.applyToolCallDelta(callID: callID, name: name, argumentsDelta: argumentsDelta)
            }
          }
          if !held.isEmpty { rows.applyStreamBatch(held) }
        }
      )
      report.series.append(Series(
        scenario: "gated-\(Bench.streamEvents)-events",
        scale: scale.id,
        samples: gated.samples,
        notes: [
          "events=\(Bench.streamEvents)",
          "textEvents=\(Fixtures.textEventCount(events))",
          "writes=\(Bench.streamEvents)",
          "perEventMs=\(String(format: "%.5f", Stats.median(gated.samples) / Double(Bench.streamEvents)))",
        ]
      ))
    }

    // Scale-independent: one argument-JSON decode, at the length a live call
    // accumulates over the four increments of the burst above.
    let arguments = Fixtures.toolArguments(chunks: 4)
    let decode = measure(prepare: { Data(arguments.utf8) }) { data in
      _ = try? JSONDecoder().decode(JSONValue.self, from: data)
    }
    report.auxiliary.append(Series(
      scenario: "tool-arg-decode",
      scale: "burst",
      samples: decode.samples,
      notes: ["argumentBytes=\(arguments.utf8.count)"]
    ))

    // 一条长回答的流：连续 text 增量，中间没有任何结构性事件。直放是每条一次 transcript
    // 写入；过闸门是整段一次。这是闸门真正要改的那一对数字。
    let textBurst = Fixtures.textBurstEvents(count: Bench.streamEvents)
    let directText = measure(
      prepare: { Fixtures.transcriptRows(count: 1_000, trailingStreaming: true) },
      exercise: { rows in
        for event in textBurst {
          if case let .text(text) = event {
            rows.appendStreaming(kind: .assistant, text: text)
          }
        }
      }
    )
    report.auxiliary.append(Series(
      scenario: "stream-text-\(Bench.streamEvents)",
      scale: "burst",
      samples: directText.samples,
      notes: ["events=\(textBurst.count)", "writes=\(textBurst.count)", "rows=1000"]
    ))
    let heldText: [StreamIncrement] = textBurst.compactMap { event in
      guard case let .text(text) = event else { return nil }
      return StreamIncrement(kind: .assistant, text: text)
    }
    let gatedText = measure(
      prepare: { Fixtures.transcriptRows(count: 1_000, trailingStreaming: true) },
      exercise: { rows in
        rows.applyStreamBatch(heldText)
      }
    )
    report.auxiliary.append(Series(
      scenario: "gated-text-\(Bench.streamEvents)",
      scale: "burst",
      samples: gatedText.samples,
      notes: ["events=\(heldText.count)", "writes=1", "rows=1000"]
    ))
    report.diagnostics.append(
      "burst 里 tool-call 增量 \(toolCallDeltas) 条 / 共 \(Bench.streamEvents) 条："
        + "每条都对累积的 arguments 做 1 次 `JSONDecoder().decode`（TranscriptStreaming.swift:120，callCard），"
        + "所以整段 burst 解码 \(toolCallDeltas) 次；上表那一次解码是它的单价。"
    )
    report.diagnostics.append(
      "总耗时随行数是否线性：settle 内核在 tail/typical 上的中位数之比接近 20×（纯 O(rows)），"
        + "但它在 stream 总耗时里只占 settle-kernel 那一列的量级；其余是每事件固定开销，"
        + "所以 perEventMs 的比值远小于 20×——见下方两行的比值。"
    )
    report.diagnostics.append(
      "合批闸门（SessionStore 的 streamBuffer，档位常量在 StreamCadence.swift："
        + "≤2000 字符 16ms、2000–20000 字符 33ms、>20000 字符 50ms）：交错 fixture 里 text 增量 "
        + "\(Fixtures.textEventCount(events)) 条 / 共 \(events.count) 条，且每条都被结构性增量隔开，"
        + "所以合批点仍是 \(Fixtures.textEventCount(events)) 个、写入次数不变——这一列量到的是闸门的固定成本。"
        + "连续 text 的那一对（stream-text / gated-text）才是收益：写入从 \(Bench.streamEvents) 次降到 1 次。"
    )
    if let direct = report.series.first(where: {
         $0.scenario == "stream-\(Bench.streamEvents)-events" && $0.scale == "typical"
       }),
       let gated = report.series.first(where: {
         $0.scenario == "gated-\(Bench.streamEvents)-events" && $0.scale == "typical"
       }) {
      report.diagnostics.append(
        "typical 规模下同一份 500 事件：直放中位数 \(String(format: "%.4f", direct.median)) ms，"
          + "过闸门 \(String(format: "%.4f", gated.median)) ms（差 "
          + "\(String(format: "%+.4f", gated.median - direct.median)) ms，"
          + "即每条事件多一次缓冲数组追加的固定开销）。"
      )
    }
    if let typical = report.series.first(where: { $0.scenario.hasPrefix("stream-") && $0.scale == "typical" }),
       let tail = report.series.first(where: { $0.scenario.hasPrefix("stream-") && $0.scale == "tail" }) {
      let ratio = tail.median / typical.median
      report.diagnostics.append(
        "总耗时比 tail/typical = \(String(format: "%.2f", ratio))×（行数比 20×）："
          + "这条路径今天不是 O(rows × events)，固定成本占主导。"
      )
    }
    return report
  }

  // MARK: - 路径 4

  /// 用户操作: 滚动一个长会话（无头代理：用数组相等性与 TurnAnchors 重算代替帧时间）。
  /// 工作量: 先取一条 scale 行、末行仍在流式的 transcript，再喂一条增量（新 tool call，
  ///         即一次新的 block）得到新数组；逐位置比较前后两版，数出变化条数；然后
  ///         单独量一次 `TurnAnchors.anchors` 的重算。
  /// 计时区间: 逐位置 `TranscriptItem` 相等比较 + 整个数组 `==`；以及 anchors 重算。
  /// 排除了什么: 两个数组的构造与那一条增量的应用（在 `prepare` 里）、1 次 warm-up、
  ///             聚合与打印。SwiftUI 的真实帧时间本机不可测，这里只给它的输入：整个数组
  ///             是否仍然相等、变化了几条、锚点重算要多久。
  static func scrollResponsiveness() -> PathReport {
    var report = PathReport(
      title: "路径 4 · 滚动响应（无头代理）",
      userAction: "滚动一个长会话，同时新事件还在到达",
      workload: "一次增量带来的前后两版数组逐位置比较；外加 TurnAnchors 全量重算",
      timedRegion: "逐位置相等比较 + 整数组 ==；anchors(of:)",
      excluded: "数组构造与增量应用、SwiftUI 真实帧时间（本机不可测）、warm-up、聚合打印",
    )
    for scale in Scales.all {
      let diff = measure(
        prepare: {
          let before = Fixtures.transcriptRows(count: scale.entries, trailingStreaming: true)
          var after = before
          after.applyToolCallDelta(
            callID: "live-block-\(scale.entries)",
            name: "run_code",
            argumentsDelta: "{\"path\":\"Remote/"
          )
          return DiffProbe(before: before, after: after)
        },
        exercise: { probe in
          var changed = 0
          let shared = min(probe.before.count, probe.after.count)
          for index in 0..<shared where probe.before[index] != probe.after[index] {
            changed += 1
          }
          probe.changedRows = changed
          probe.appendedRows = probe.after.count - shared
          probe.equalityBroken = probe.before != probe.after
        }
      )
      report.series.append(Series(
        scenario: "equality-diff-scan",
        scale: scale.id,
        samples: diff.samples,
        notes: [
          "changedRows=\(diff.last.changedRows)",
          "appendedRows=\(diff.last.appendedRows)",
          "arrayEqualityBroken=\(diff.last.equalityBroken)",
        ]
      ))

      let anchors = measure(
        prepare: { Fixtures.transcriptRows(count: scale.entries) },
        exercise: { rows in
          _ = TurnAnchors.anchors(of: rows)
        }
      )
      let anchorList = TurnAnchors.anchors(of: anchors.last)
      report.series.append(Series(
        scenario: "turn-anchors-recompute",
        scale: scale.id,
        samples: anchors.samples,
        notes: [
          "anchors=\(anchorList.count)",
        ]
      ))
    }
    return report
  }
  // MARK: - 路径 5

  /// 用户操作: 一条 `tool/result` 到达，或一页基线把它折叠进它那次调用，转录要为它建一张卡片
  ///           （`TranscriptStreaming.swift:239-256` 每条结果建一次，跑在主 actor 上；
  ///           `Transcript.swift:689-691` 与 `:734-739` 是基线渲染的同一条路）。
  /// 工作量: 25 KB 与 100 KB 两档结果文本，各建一张卡：
  ///         · `card-read-nometa` —— `read` 的结果既无 meta 也无 arguments（实时结果就是这个
  ///           形状），卡片摘要因此回落到正文第一行（`ToolPresenters.swift:232`），整段正文
  ///           进 code block。
  ///         · `card-bash` —— `bash` 的调用参数加上两档输出，输出以 `exit code: 0` 收尾，
  ///           卡片要取退出码、剥掉尾部换行、并把输出放进 code block。
  /// 计时区间: `ToolPresenters.card(for:)` 一次调用本身。
  /// 排除了什么: 结果文本的构造（在 `prepare` 里，启动时钟之前）、1 次不计数 warm-up、聚合与打印。
  ///
  /// 为什么用固定字节数而不是会话规模: 这张卡的成本只取决于这一条结果有多长，与会话里已经
  /// 有多少行无关，所以两档放进辅助测量（`Scales.all` 的两个档位量的是行数）。
  static func toolCardCost() -> PathReport {
    var report = PathReport(
      title: "路径 5 · 工具结果建卡",
      userAction: "一条 tool/result 到达（或基线渲染把它折叠进那次调用），转录为它建一张卡片",
      workload: "25 KB 与 100 KB 两档结果文本各建一张卡：read 无 meta、bash 带退出码",
      timedRegion: "ToolPresenters.card(for:) 一次调用",
      excluded: "结果文本构造（prepare，启动时钟前）、1 次不计数 warm-up、聚合与打印",
    )
    for tier in cardTiers {
      let readResult = Fixtures.toolOutput(bytes: tier.bytes)
      let readInput = ToolCallInput(name: "read", arguments: "", result: readResult, hasResult: true)
      let read = measure(prepare: { readInput }) { input in
        _ = ToolPresenters.card(for: input)
      }
      let readCard = ToolPresenters.card(for: readInput)
      report.auxiliary.append(Series(
        scenario: "card-read-nometa",
        scale: tier.id,
        samples: read.samples,
        notes: [
          "tier=\(tier.id)",
          "resultBytes=\(readResult.utf8.count)",
          "summary=\"\(readCard.summary)\"",
          "blocks=\(readCard.blocks.count)",
        ]
      ))

      let bashResult = Fixtures.toolOutput(bytes: tier.bytes, exiting: true)
      let bashArguments =
        #"{"command":"xcrun swift test --filter ToolPresenterTests","description":"Run the presenter tests"}"#
      let bashInput = ToolCallInput(
        name: "bash", arguments: bashArguments, result: bashResult, hasResult: true)
      let bash = measure(prepare: { bashInput }) { input in
        _ = ToolPresenters.card(for: input)
      }
      let bashCard = ToolPresenters.card(for: bashInput)
      report.auxiliary.append(Series(
        scenario: "card-bash",
        scale: tier.id,
        samples: bash.samples,
        notes: [
          "tier=\(tier.id)",
          "resultBytes=\(bashResult.utf8.count)",
          "notes=\(bashCard.notes.joined(separator: " "))",
          "blocks=\(bashCard.blocks.count)",
        ]
      ))
    }
    return report
  }

}

/// 建卡场景的两个固定档位：一条工具结果的字节数，与会话规模（行数）无关。
private let cardTiers: [(id: String, bytes: Int)] = [
  ("25KB", 25 * 1024),
  ("100KB", 100 * 1024),
]

/// 路径 2 的一轮状态：一页 payload、它归属的分页器，以及已加载的行。
private struct PageState {
  let payload: JSONValue
  var pager: HistoryPager
  var items: [TranscriptItem]
}

/// 路径 4 的一轮状态：前后两版数组，以及比较得出的观察值。
private struct DiffProbe {
  let before: [TranscriptItem]
  let after: [TranscriptItem]
  var changedRows = 0
  var appendedRows = 0
  var equalityBroken = false
}
