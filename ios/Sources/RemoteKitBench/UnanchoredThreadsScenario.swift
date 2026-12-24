import Foundation
import RemoteKit

extension Scenarios {
  /// One evaluation of the rule behind `SessionStore.unanchoredThreads`, at each scale.
  ///
  /// 用户操作: 长跑任务正在跑，流式增量一条条落地；正文末尾那排「没有卡片可挂」的子代理线程
  ///           （读点 Remote/App/SessionDetailView.swift:1812，求值的是
  ///           SessionStore 的 `unanchoredThreads`）随转录正文每次重绘重新求值一次。
  /// 工作量: 一条 规模 行的转录 × 6 个子代理线程；一次求值 = 全表扫一遍 `callID` 建一个 Set，
  ///         再用它过滤 6 个线程。
  /// 计时区间: 只有这一次求值本身 —— `unanchored-rule` 那一列是 store 里原来的四行
  ///           （逐字搬来），`unanchored-hit` / `unanchored-cold` 两列是同一件事在
  ///           `ThreadAnchors` 里的两个入口: 行没动过（命中那份记住的锚点集）与行刚写过
  ///           （重扫一遍）。
  /// 排除了什么: 转录与线程目录的构造（在 `prepare` 里，启动时钟之前）、1 次不计数的 warm-up、
  ///             聚合与打印。
  ///
  /// 为什么这条规则抄在 lane 里，而不是直接求 `store.unanchoredThreads`:
  /// `SessionStore` 的行只从 socket 进来 —— release 里没有别的入口（种子方法全在
  /// `#if DEBUG` 里，而这条 lane 只跑 release 产物），所以一个无头进程造不出一条 20,000 行的
  /// store。`unanchored-rule` 因此既是最先落地的基线，也是修复后**不动**的对照列: 同一个
  /// fixture、同一条规则，读数不该变；变了的是 store 每次重绘还要不要跑它。
  static func unanchoredThreads() -> PathReport {
    var report = PathReport(
      title: "路径 5 · 子代理线程列表（无头代理）",
      userAction: "长跑任务正在跑，流式增量不断落地；转录末尾那排没有卡片可挂的子代理线程随正文每次重绘重新求值",
      workload: "一条 规模 行的转录 × 6 个子代理线程；一次求值 = 全表扫 callID 建 Set + 过滤 6 个线程",
      timedRegion: "rule(rows:threads:) 一次，或 ThreadAnchors.unanchored 一次（命中 / 重扫）",
      excluded: "转录与线程目录的构造（prepare 里，时钟之外）、1 次不计数 warm-up、聚合与打印",
    )

    for scale in Scales.all {
      let rows = Fixtures.transcriptRows(count: scale.entries)
      let threads = Fixtures.subagentThreads(for: rows)
      let kept = rule(rows: rows, threads: threads)
      let notes = [
        "rows=\(rows.count)",
        "threads=\(threads.count)",
        "unanchored=\(kept.count)",
        "toolCallRows=\(rows.reduce(0) { $0 + ($1.kind == .toolCall ? 1 : 0) })",
      ]

      // 对照列：修复前后都不动的那四行。
      let baseline = measure(prepare: { (rows: rows, threads: threads) }) { state in
        _ = rule(rows: state.rows, threads: state.threads)
      }
      report.series.append(Series(
        scenario: "unanchored-rule",
        scale: scale.id,
        samples: baseline.samples,
        notes: notes
      ))

      // 命中：行自上次求值以来没动过（版本号未变）。store 在一次重绘里第二次读它，或者读它
      // 之后只有与转录无关的状态变了，走的就是这条路径。
      let hit = measure(
        prepare: {
          var state = AnchorState(rows: rows, threads: threads)
          _ = state.anchors.unanchored(state.threads, in: state.rows, revision: state.revision)
          return state
        },
        exercise: { state in
          _ = state.anchors.unanchored(state.threads, in: state.rows, revision: state.revision)
        }
      )
      report.series.append(Series(
        scenario: "unanchored-hit",
        scale: scale.id,
        samples: hit.samples,
        notes: notes + ["revision=unchanged"]
      ))

      // 重扫：行刚被写过（每次迭代把版本号推一格），也就是一次流式批次落地之后的那一次求值。
      let cold = measure(
        prepare: { AnchorState(rows: rows, threads: threads) },
        exercise: { state in
          state.revision &+= 1
          _ = state.anchors.unanchored(state.threads, in: state.rows, revision: state.revision)
        }
      )
      report.series.append(Series(
        scenario: "unanchored-cold",
        scale: scale.id,
        samples: cold.samples,
        notes: notes + ["revision=bumped"]
      ))

      report.diagnostics.append(
        "[\(scale.id)] \(rows.count) 行 × \(threads.count) 个线程：\(kept.count) 个没有卡片可挂"
          + "（\(kept.map(\.childID).joined(separator: ","))），其余 \(threads.count - kept.count) 个落在"
          + "行上真的有的 call 上。三列的成员与顺序完全相同 —— 变的只是要不要扫那 "
          + "\(rows.count) 行。"
      )
    }
    return report
  }
}

/// 两列共用的状态：行、线程目录、以及 store 在两次求值之间留着的那份记忆。
private struct AnchorState {
  var rows: [TranscriptItem]
  var threads: [SubagentThread]
  var anchors = ThreadAnchors()
  var revision: UInt64 = 0
}

/// `SessionStore.unanchoredThreads` 原来的正文，逐字搬来 —— 修复前后都跑的那一列。
private func rule(rows: [TranscriptItem], threads: [SubagentThread]) -> [SubagentThread] {
  let anchors = Set(rows.compactMap { $0.kind == .toolCall ? $0.callID : nil })
  return threads.filter { thread in
    guard let callID = thread.callID else { return true }
    return !anchors.contains(callID)
  }
}

extension Fixtures {
  /// 六条线程，落在一条 `rows` 描述的转录上，形状是一个真会话会有的那样:
  ///
  /// - 三条锚在行上真的有的 call 上 —— 卡片在屏幕上，线程挂在它下面；
  /// - 两条锚在这个窗口里没有的 call 上 —— 派生那个 call 的行滚出了窗口，或者这次连接
  ///   没有看到它；
  /// - 一条根本不点名 call —— host 没能把派生和调用对上（docs/protocol-v1.md §22），
  ///   它按「永远算未锚定」处理。
  ///
  /// 六个 `childID` 两两不同，所以这份 fixture 上任何一次求值的结果都是确定的。
  static func subagentThreads(for rows: [TranscriptItem]) -> [SubagentThread] {
    let carried = rows.compactMap { $0.kind == .toolCall ? $0.callID : nil }
    var threads: [SubagentThread] = carried.prefix(3).enumerated().map { index, callID in
      SubagentThread(
        childID: "bench-child-anchored-\(index)",
        callID: callID,
        label: "anchored probe \(index)",
        mode: "continuable",
        state: .settled,
        anchorSeq: 462 + index
      )
    }
    for index in 0..<2 {
      threads.append(SubagentThread(
        childID: "bench-child-offscreen-\(index)",
        callID: "bench-call-not-in-window-\(index)",
        label: "offscreen probe \(index)",
        mode: "continuable",
        state: .running,
        anchorSeq: 470 + index
      ))
    }
    threads.append(SubagentThread(
      childID: "bench-child-uncorrelated",
      label: "uncorrelated probe",
      state: .restored,
      anchorSeq: 480
    ))
    return threads
  }
}
