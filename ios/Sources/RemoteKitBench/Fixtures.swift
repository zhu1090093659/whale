import Foundation
import RemoteKit

/// Deterministic synthetic inputs for the bench lane.
///
/// Nothing here reads the machine it runs on: every string is one of the
/// constants below, every count comes from the caller, and nothing is random —
/// the same scale produces byte-identical fixtures on every run, so a number
/// from this lane is comparable with the next run's.
///
/// The payload shapes are the ones `SnapshotRenderer` documents it reads
/// (`Remote/Sources/RemoteKit/Transcript.swift`): a `turns` array of `entries`,
/// each entry carrying `type`, `seq` and `data`.
enum Fixtures {
  // MARK: - Constants

  /// A prompt-shaped row: long enough that string comparison is not free, short
  /// enough that 20,000 of them are not the point of the measurement.
  private static let prompt =
    "把 TranscriptStreaming 的增量折叠路径量一次，并说明总耗时是否随行数线性增长。"

  /// A reasoning block. Two blocks per assistant message is what the harness
  /// actually writes for a thinking model.
  private static let reasoning =
    "The fold walks every row to settle the trailing block, so a delta that opens a "
    + "new block is an O(rows) event, not an O(1) one. That is the shape worth measuring."

  /// An answer block.
  private static let answer =
    "Measured at two scales: the per-event cost is what tells us whether the live path "
    + "stays flat as a session grows, and the tail number is where it would show up first."

  /// A tool result body.
  private static let toolResult =
    "read 345 lines from Remote/Sources/RemoteKit/Transcript.swift"

  /// The `arguments` string a `tool/call` carries.
  private static func arguments(_ index: Int) -> String {
    "{\"path\":\"Remote/Sources/RemoteKit/Transcript.swift\",\"mode\":\"read\",\"limit\":\(index % 400)}"
  }

  // MARK: - Protocol payloads

  /// One `session.snapshot` payload with `entryCount` durable entries.
  ///
  /// The mix is the vocabulary a real host writes: prompts, assistant answers
  /// with reasoning beside the text, tool calls and the results that fold back
  /// into them, plus the two event types the renderer deliberately skips
  /// (`turn/start`, `session/title`) and a rare type it does not know at all.
  static func snapshotPayload(
    entryCount: Int,
    entriesPerTurn: Int = 20,
    withFoldedResults: Bool = true
  ) -> JSONValue {
    var turns: [JSONValue] = []
    var turnEntries: [JSONValue] = []
    for index in 0..<entryCount {
      turnEntries.append(entry(index: index, withFoldedResults: withFoldedResults))
      if turnEntries.count == entriesPerTurn || index == entryCount - 1 {
        turns.append(.object([
          "entries": .array(turnEntries),
          "startedAt": .int(1_760_000_000_000 + index),
        ]))
        turnEntries = []
      }
    }
    return .object([
      "turns": .array(turns),
      "lastSeq": .int(entryCount),
      "empty": .bool(false),
    ])
  }

  /// One `session.history` result: the same entry shape as a snapshot, plus the
  /// cursor fields `SessionHistory.page(from:)` reads.
  static func historyPagePayload(entryCount: Int, entriesPerTurn: Int = 20) -> JSONValue {
    var payload = snapshotPayload(entryCount: entryCount, entriesPerTurn: entriesPerTurn)
    guard case .object(var fields) = payload else { return payload }
    fields["hasMore"] = .bool(true)
    // The cursor the client would ask for next: one row older than this page's
    // oldest entry. The client's own `oldestCursor` starts one past the page, so
    // the two differ and paging stays open, which is the ordinary case.
    fields["nextBefore"] = .int(entryCount)
    payload = .object(fields)
    return payload
  }

  /// One durable entry of the payload above.
  ///
  /// `withFoldedResults` decides what the two `tool/result` slots become: the
  /// result that folds into its call (`attaching`, Transcript.swift:66 → :70) or
  /// a no-op `turn/start` entry. Both variants produce **the same number of
  /// rows** and the same number of tool calls, and the renderer builds exactly
  /// one card per call either way (an answered call at the fold, an unanswered
  /// one in the post-loop pass at :322), so the difference between their render
  /// times is the fold's own work, not an extra card build.
  private static func entry(index: Int, withFoldedResults: Bool) -> JSONValue {
    let seq: JSONValue = .int(index + 1)
    switch index % 10 {
    case 0:
      return .object([
        "type": .string("user/message"),
        "seq": seq,
        "data": .object(["text": .string(prompt)]),
      ])
    case 1:
      // A thought beside the answer: two rows from one entry.
      return .object([
        "type": .string("assistant/message"),
        "seq": seq,
        "data": .object(["message": .object([
          "content": .array([
            .object(["type": .string("reasoning"), "text": .string(reasoning)]),
            .object(["type": .string("text"), "text": .string(answer)]),
          ]),
        ])]),
      ])
    case 2:
      return toolCall(index: index, name: "run_code", seq: seq)
    case 3:
      return withFoldedResults
        ? toolResultEntry(callID: "call-\(index - 1)", seq: seq)
        : noOpEntry(seq: seq)
    case 4:
      return .object([
        "type": .string("assistant/message"),
        "seq": seq,
        "data": .object(["message": .object([
          "content": .array([.object(["type": .string("text"), "text": .string(answer)])]),
        ])]),
      ])
    case 5:
      return .object(["type": .string("turn/start"), "seq": seq, "data": .object([:])])
    case 6:
      return toolCall(index: index, name: "read_file", seq: seq)
    case 7:
      return withFoldedResults
        ? toolResultEntry(callID: "call-\(index - 1)", seq: seq)
        : noOpEntry(seq: seq)
    case 8:
      // A call published inside the message as well; the renderer skips that
      // spelling so it is not drawn twice.
      return .object([
        "type": .string("assistant/message"),
        "seq": seq,
        "data": .object(["message": .object([
          "content": .array([
            .object(["type": .string("text"), "text": .string(answer)]),
            .object(["type": .string("tool-call"), "text": .string("skipped")]),
          ]),
        ])]),
      ])
    default:
      // A type this client does not render: one in fifty, so `unknownTypes`
      // stays a set and not the dominant cost.
      let type = index % 50 == 9 ? "host/heartbeat" : "session/title"
      return .object(["type": .string(type), "seq": seq, "data": .object([:])])
    }
  }

  private static func toolCall(index: Int, name: String, seq: JSONValue) -> JSONValue {
    .object([
      "type": .string("tool/call"),
      "seq": seq,
      "data": .object([
        "callId": .string("call-\(index)"),
        "name": .string(name),
        "arguments": .string(arguments(index)),
      ]),
    ])
  }

  private static func noOpEntry(seq: JSONValue) -> JSONValue {
    .object(["type": .string("turn/start"), "seq": seq, "data": .object([:])])
  }

  private static func toolResultEntry(callID: String, seq: JSONValue) -> JSONValue {
    .object([
      "type": .string("tool/result"),
      "seq": seq,
      "data": .object([
        "message": .object([
          "toolCallId": .string(callID),
          "isError": .bool(false),
          "content": .array([
            .object(["type": .string("text"), "text": .string(toolResult)]),
          ]),
        ]),
      ]),
    ])
  }

  /// How many `tool/result` entries fold into a call at this entry count —
  /// i.e. how many times the renderer rebuilds a card over one `tool/call`.
  static func foldedResultCount(entryCount: Int) -> Int {
    (0..<max(0, entryCount)).reduce(0) { count, index in
      let slot = index % 10
      return count + ((slot == 3 || slot == 7) ? 1 : 0)
    }
  }

  // MARK: - Transcript rows

  /// `count` rows of an already-loaded transcript, in the shape a live session
  /// holds: a prompt opens each turn, then reasoning, an answer, a tool call and
  /// the result that folded into it.
  ///
  /// Tool rows are built through the public live path
  /// (`applyToolCallDelta`) so they carry the card the app actually shows; a
  /// hand-built row would make the Codable numbers cheaper than real ones.
  static func transcriptRows(count: Int, trailingStreaming: Bool = false) -> [TranscriptItem] {
    var rows: [TranscriptItem] = []
    rows.reserveCapacity(count)
    var callIndex = 0
    for index in 0..<count {
      switch index % 6 {
      case 0:
        rows.append(TranscriptItem(kind: .user, text: prompt))
      case 1:
        rows.append(TranscriptItem(kind: .reasoning, text: reasoning))
      case 2, 5:
        rows.append(TranscriptItem(kind: .assistant, text: answer))
      case 3:
        callIndex += 1
        rows.append(toolCallRow(
          callID: "row-call-\(callIndex)",
          name: callIndex % 2 == 0 ? "run_code" : "read_file",
          index: index
        ))
      default:
        rows.append(TranscriptItem(
          kind: .toolResult,
          text: toolResult,
          callID: "row-call-\(callIndex)",
          toolName: "read_file"
        ))
      }
    }
    if trailingStreaming, !rows.isEmpty {
      rows[rows.count - 1].streaming = true
    }
    return rows
  }

  /// One tool-call row with its card, built by the live folding path.
  private static func toolCallRow(callID: String, name: String, index: Int) -> TranscriptItem {
    var rows: [TranscriptItem] = []
    rows.applyToolCallDelta(callID: callID, name: name, argumentsDelta: arguments(index))
    return rows[0]
  }

  // MARK: - Tool results

  /// The line shapes a tool result is built from: the numbered source line `read`
  /// prints, the bilingual prose this machine's sessions carry (three-byte
  /// characters, which is what makes a grapheme walk cost more than a byte scan),
  /// and a line with `<` and `>` in it, which is what a source or HTML result
  /// looks like.
  private static let resultLines = [
    "  %d: let card = ToolPresenters.card(for: ToolCallInput(name: name, arguments: text))",
    "第%d行：折叠要走过每一行才能收口末尾那个 block，这条路径才是值得量的形状。",
    "  %d: // the fold walks every row to settle the trailing block of the answer",
    "  %d: <section id=\"people\"><p>name</p></section>",
  ]

  /// One tool result of about `bytes` UTF-8 bytes, as the transcript receives it.
  ///
  /// `exiting` appends the line the shell family ends its output with, which is what
  /// `exitNote` reads back into the card's note.
  static func toolOutput(bytes: Int, exiting: Bool = false) -> String {
    var text = ""
    text.reserveCapacity(bytes + 64)
    var written = 0
    var index = 0
    while written < bytes {
      var line = String(format: resultLines[index % resultLines.count], index)
      line += "\n"
      written += line.utf8.count
      text += line
      index += 1
    }
    if exiting { text += "exit code: 0\n" }
    return text
  }

  // MARK: - run_code programs

  /// One `run_code` program of about `bytes` UTF-8 bytes: ordinary statements, and a
  /// literal `tools.<name>(…)` call every `callEvery` lines — a real program spreads its
  /// calls through the body rather than stacking them at the top. The lines between
  /// carry the same spelling inside a comment and inside a string, which the scan has
  /// to read as text.
  static func program(bytes: Int, callEvery: Int = 48) -> String {
    var text = ""
    text.reserveCapacity(bytes + 128)
    var written = 0
    var index = 0
    while written < bytes {
      let line: String
      if index % callEvery == 0 {
        line = "const out\(index) = await tools.read({ file_path: \"Remote/Sources/RemoteKit/ToolPresenters.swift\" })\n"
      } else {
        switch index % 4 {
        case 0:
          line = "// tools.write({ file_path: \"ignored\" }) is text, not a call\n"
        case 1:
          line = "const note\(index) = \"tools.bash({ command: \\\"echo hi\\\" })\"\n"
        case 2:
          line = "const rows\(index) = compute(\(index)) + offset(\(index)) // 普通代码行，不是调用\n"
        default:
          line = "const value\(index) = table[\(index % 7)] ?? fallback(\(index))\n"
        }
      }
      written += line.utf8.count
      text += line
      index += 1
    }
    return text
  }

  // MARK: - Streaming events

  /// One increment of the live stream, as the store applies it.
  enum StreamEvent {
    /// A `tool-call` increment: a new call when its id is new, otherwise more of
    /// that call's arguments.
    case toolCallDelta(callID: String, name: String, argumentsDelta: String)
    /// A block of assistant text still arriving.
    case text(text: String)
  }

  /// The arguments string a live call has accumulated after `chunks`
  /// increments — the string `applyToolCallDelta` re-decodes on every one of
  /// those increments (TranscriptStreaming.swift:120).
  static func toolArguments(chunks: Int) -> String {
    var text = "{\"path\":\"Remote/Sources/RemoteKit/"
    for _ in 1..<max(1, chunks) { text += "Transcript" }
    return text + "Transcript.swift\",\"mode\":\"read\"}"
  }

  /// How many of the burst's events are `tool-call` increments, which is
  /// exactly how many argument-JSON decodes the burst performs.
  static func toolCallDeltaCount(_ events: [StreamEvent]) -> Int {
    events.reduce(0) { count, event in
      if case .toolCallDelta = event { return count + 1 }
      return count
    }
  }

  /// How many of the burst's events are pure-text increments — the ones the gate holds.
  static func textEventCount(_ events: [StreamEvent]) -> Int {
    events.reduce(0) { count, event in
      if case .text = event { return count + 1 }
      return count
    }
  }

  /// `count` assistant text deltas and nothing else: one long answer streaming in.
  ///
  /// The mixed burst above interleaves tool-call increments, and every one of those is
  /// structural — the gate flushes ahead of it, so nothing there can coalesce. This is the
  /// shape the gate exists for: consecutive text deltas with no structural arrival
  /// between them, which is what a model writing an answer actually sends.
  static func textBurstEvents(count: Int) -> [StreamEvent] {
    (0..<count).map { index in
      .text(text: "第\(index)段增量文本，用来让这一行继续变长。")
    }
  }

  /// The increment sequence the streaming path is fed, `count` events long.
  ///
  /// The mix is the one a busy turn produces: two new tool calls per ten events,
  /// six argument increments into the most recent call, and two assistant text
  /// deltas — which is what makes a delta that opens a block (and therefore
  /// settles every row) common enough to show up in the per-event number.
  static func streamEvents(count: Int) -> [StreamEvent] {
    var events: [StreamEvent] = []
    events.reserveCapacity(count)
    var lastCall = "stream-call-0"
    for index in 0..<count {
      switch index % 10 {
      case 0, 6:
        lastCall = "stream-call-\(index)"
        events.append(.toolCallDelta(
          callID: lastCall,
          name: index == 0 ? "run_code" : "read_file",
          argumentsDelta: "{\"path\":\"Remote/Sources/RemoteKit/"
        ))
      case 1, 2, 3:
        events.append(.toolCallDelta(
          callID: lastCall,
          name: "read_file",
          argumentsDelta: index == 3 ? "Transcript.swift\",\"mode\":\"read\"}" : "Transcript"
        ))
      case 4, 9:
        events.append(.text(text: "增量文本，用来开启一个新的 block。"))
      default:
        events.append(.toolCallDelta(
          callID: lastCall,
          name: "read_file",
          argumentsDelta: ",\"limit\":\(index)"
        ))
      }
    }
    return events
  }
}
