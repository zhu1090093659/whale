import Foundation

extension Array where Element == TranscriptItem {
  public mutating func appendStreaming(kind: TranscriptItem.Kind, text: String, turn: Int? = nil) {
    guard !text.isEmpty else { return }
    if let last = last, last.kind == kind, last.streaming {
      self[count - 1].text += text
      if self[count - 1].turn == nil { self[count - 1].turn = turn }
      return
    }
    settleStreamingRows()
    append(TranscriptItem(kind: kind, text: text, streaming: true, turn: turn))
  }
  public mutating func appendUserMessage(
    text: String,
    attachments: [MessageAttachment] = [],
    fromPerson: Bool = true,
    sourceKind: String? = "user",
    turn: Int? = nil
  ) {
    guard !text.isEmpty || !attachments.isEmpty else { return }
    settleStreamingRows()
    append(TranscriptItem(
      kind: .user,
      text: text,
      attachments: attachments.isEmpty ? nil : attachments,
      fromPerson: fromPerson,
      turn: turn,
      sourceKind: sourceKind,
      jobNotice: JobNotice.matching(sourceKind: sourceKind, text: text)
    ))
  }
  @discardableResult
  public mutating func appendTaskMessage(
    _ task: TaskMessage,
    text: String,
    time: Double? = nil,
    turn: Int? = nil,
    seq: Int? = nil
  ) -> Bool {
    if let callID = task.callID {
      let exists = withUnsafeBufferPointer { buf -> Bool in
        for i in 0..<buf.count {
          if buf[i].task?.callID == callID { return true }
        }
        return false
      }
      if exists { return false }
    }
    if let seq {
      let exists = withUnsafeBufferPointer { buf -> Bool in
        for i in 0..<buf.count {
          if buf[i].task?.covers(seq: seq) == true { return true }
        }
        return false
      }
      if exists { return false }
    }
    if task.kind == .relay, let last = indices.last, let open = self[last].task,
       open.canMerge(with: task) {
      self[last].text += "\n\n" + text
      self[last].task = open.merging(seq: seq)
      if let time { self[last].time = time }
      if let seq { self[last].seq = seq }
      return true
    }
    settleStreamingRows()
    append(TranscriptItem(
      kind: task.direction == .outbound ? .toolCall : .user,
      text: text,
      callID: task.callID ?? "",
      toolName: task.toolName ?? "",
      time: time,
      fromPerson: task.kind == .sent ? nil : false,
      turn: turn,
      sourceKind: task.sourceKind ?? "tool",
      seq: seq,
      task: task.recording(seq: seq)
    ))
    return true
  }
  public mutating func applyStreamBatch(_ increments: [StreamIncrement]) {
    guard !increments.isEmpty else { return }
    var runKind = increments[0].kind
    var runText = increments[0].text
    var runTurn = increments[0].turn
    for increment in increments.dropFirst() {
      if increment.kind == runKind {
        runText += increment.text
        if runTurn == nil { runTurn = increment.turn }
        continue
      }
      if !runText.isEmpty { appendStreaming(kind: runKind, text: runText, turn: runTurn) }
      runKind = increment.kind
      runText = increment.text
      runTurn = increment.turn
    }
    if !runText.isEmpty { appendStreaming(kind: runKind, text: runText, turn: runTurn) }
  }
  public mutating func settleStreamingRows() {
    let anyStreaming = withUnsafeBufferPointer { buf -> Bool in
      guard let base = buf.baseAddress else { return false }
      var i = buf.count - 1
      while i >= 0 {
        if base[i].streaming { return true }
        i -= 1
      }
      return false
    }
    guard anyStreaming else { return }
    withUnsafeMutableBufferPointer { buf in
      guard let base = buf.baseAddress else { return }
      for i in 0..<buf.count where base[i].streaming {
        base[i].streaming = false
      }
    }
  }
  internal func findLastToolCall(callID: String) -> Int? {
    guard !callID.isEmpty else { return nil }
    return withUnsafeBufferPointer { buf -> Int? in
      guard let base = buf.baseAddress else { return nil }
      var i = buf.count - 1
      while i >= 0 {
        if base[i].kind == .toolCall && base[i].callID == callID {
          return i
        }
        i -= 1
      }
      return nil
    }
  }
  public mutating func applyToolCallDelta(
    callID: String,
    name: String,
    argumentsDelta: String,
    turn: Int? = nil
  ) {
    // CE-21: empty callID must never merge into an unrelated call row with empty callID.
    if !callID.isEmpty, let index = findLastToolCall(callID: callID) {
      applyToolCallDeltaAt(index: index, callID: callID, name: name, argumentsDelta: argumentsDelta, turn: turn)
      return
    }
    settleStreamingRows()
    appendNewToolCall(callID: callID, name: name, argumentsDelta: argumentsDelta, turn: turn)
  }
  internal mutating func applyToolCallDeltaAt(
    index: Int,
    callID: String,
    name: String,
    argumentsDelta: String,
    turn: Int?
  ) {
    let resolved = self[index].toolName.isEmpty ? name : self[index].toolName
    if TaskMessage.isOutboundTool(resolved) {
      if self[index].task == nil {
        let complete = advanceJSONAndAppend(at: index, delta: argumentsDelta)
        if complete {
          takeOutboundWords(at: index, name: resolved, callID: callID)
        }
      }
      if self[index].turn == nil { self[index].turn = turn }
      return
    }
    let previousName = self[index].toolName
    let complete = advanceJSONAndAppend(at: index, delta: argumentsDelta)
    if previousName.isEmpty { self[index].toolName = name }
    let nameChanged = previousName != self[index].toolName
    if complete, let decoded = JSONValue.parse(self[index].text) {
      self[index].card = Self.callCard(
        name: self[index].toolName,
        arguments: self[index].text,
        decoded: decoded
      )
    } else if self[index].card == nil || nameChanged {
      self[index].card = Self.callCard(
        name: self[index].toolName,
        arguments: "{}",
        decoded: .object([:])
      )
    }
    if self[index].turn == nil { self[index].turn = turn }
  }
  internal mutating func appendNewToolCall(
    callID: String,
    name: String,
    argumentsDelta: String,
    turn: Int?
  ) {
    if TaskMessage.isOutboundTool(name) {
      append(outboundRow(callID: callID, name: name, arguments: argumentsDelta, turn: turn))
      return
    }
    var jsonState = TranscriptItem.StreamingJSONState()
    jsonState.feed(argumentsDelta)
    let card: ToolCard
    if jsonState.isPotentiallyComplete, let decoded = JSONValue.parse(argumentsDelta) {
      card = Self.callCard(name: name, arguments: argumentsDelta, decoded: decoded)
    } else {
      card = Self.callCard(name: name, arguments: "{}", decoded: .object([:]))
    }
    var item = TranscriptItem(
      kind: .toolCall,
      text: argumentsDelta,
      callID: callID,
      toolName: name,
      card: card,
      turn: turn
    )
    item._streamingJSONState = jsonState
    append(item)
  }
  @inline(__always)
  private mutating func advanceJSONAndAppend(at index: Int, delta: String) -> Bool {
    let beforeBytes = self[index].text.utf8.count
    self[index].text += delta
    var state = self[index]._streamingJSONState ?? TranscriptItem.StreamingJSONState()
    if state.trackedBytes == beforeBytes {
      state.feed(delta)
    } else {
      state = TranscriptItem.StreamingJSONState()
      state.feed(self[index].text)
    }
    self[index]._streamingJSONState = state
    return state.isPotentiallyComplete
  }
  public mutating func applyToolResultDelta(
    callID: String,
    output: String,
    isError: Bool,
    meta: JSONValue?,
    turn: Int? = nil
  ) {
    // CE-21: settle any open streaming rows when a tool result lands.
    settleStreamingRows()
    if !callID.isEmpty, let index = findLastToolCall(callID: callID) {
      self[index] = self[index].attaching(result: output, isError: isError, meta: meta)
      if self[index].turn == nil { self[index].turn = turn }
      return
    }
    let name = toolName(of: callID)
    append(TranscriptItem(
      kind: .toolResult,
      text: output,
      callID: callID,
      toolName: name,
      card: ToolPresenters.card(for: ToolCallInput(
        name: name, arguments: "", result: output, isError: isError, hasResult: true, meta: meta
      )),
      isError: isError,
      turn: turn
    ))
  }
  private mutating func takeOutboundWords(at index: Int, name: String, callID: String) {
    guard let arguments = TaskMessage.arguments(.string(self[index].text)),
          let sent = TaskMessage.outbound(name: name, arguments: arguments, callID: callID)
    else { return }
    self[index].text = sent.text
    self[index].task = sent.message
  }
  private func outboundRow(
    callID: String,
    name: String,
    arguments: String,
    turn: Int?
  ) -> TranscriptItem {
    var state = TranscriptItem.StreamingJSONState()
    state.feed(arguments)
    var row = TranscriptItem(
      kind: .toolCall,
      text: arguments,
      callID: callID,
      toolName: name,
      turn: turn,
      sourceKind: "tool"
    )
    if state.isPotentiallyComplete,
       let parsed = TaskMessage.arguments(.string(arguments)),
       let sent = TaskMessage.outbound(name: name, arguments: parsed, callID: callID) {
      row.text = sent.text
      row.task = sent.message
    } else {
      row._streamingJSONState = state
    }
    return row
  }
  private func toolName(of callID: String) -> String {
    guard let idx = findLastToolCall(callID: callID) else { return "" }
    return self[idx].toolName
  }
  private static func callCard(name: String, arguments: String, decoded: JSONValue) -> ToolCard {
    ToolPresenters.card(
      for: ToolCallInput(name: name, arguments: arguments, predecodedArgs: decoded)
    )
  }
}

public struct TranscriptStreamIndex: Sendable {
  private var streamingIndices: [Int] = []
  private var callIndices: [String: Int] = [:]
  private var indexedCount: Int = -1
  public init() {}
  public mutating func invalidate() {
    streamingIndices.removeAll(keepingCapacity: true)
    callIndices.removeAll(keepingCapacity: true)
    indexedCount = -1
  }
  public mutating func rebuild(from rows: [TranscriptItem]) {
    streamingIndices.removeAll(keepingCapacity: true)
    callIndices.removeAll(keepingCapacity: true)
    rows.withUnsafeBufferPointer { buf in
      guard let base = buf.baseAddress else { return }
      for i in 0..<buf.count {
        if base[i].streaming { streamingIndices.append(i) }
        if base[i].kind == .toolCall && !base[i].callID.isEmpty {
          callIndices[base[i].callID] = i
        }
      }
    }
    indexedCount = rows.count
  }
  @inline(__always)
  private mutating func ensureValid(for rows: [TranscriptItem]) {
    if indexedCount != rows.count {
      rebuild(from: rows)
    }
  }
  public mutating func settleStreamingRows(in rows: inout [TranscriptItem]) {
    ensureValid(for: rows)
    guard !streamingIndices.isEmpty else { return }
    for idx in streamingIndices where idx < rows.count && rows[idx].streaming {
      rows[idx].streaming = false
    }
    streamingIndices.removeAll(keepingCapacity: true)
  }
  public mutating func appendStreaming(
    in rows: inout [TranscriptItem],
    kind: TranscriptItem.Kind,
    text: String,
    turn: Int? = nil
  ) {
    guard !text.isEmpty else { return }
    ensureValid(for: rows)
    if let last = rows.last, last.kind == kind, last.streaming {
      rows[rows.count - 1].text += text
      if rows[rows.count - 1].turn == nil { rows[rows.count - 1].turn = turn }
      return
    }
    settleStreamingRows(in: &rows)
    rows.append(TranscriptItem(kind: kind, text: text, streaming: true, turn: turn))
    streamingIndices.append(rows.count - 1)
    indexedCount = rows.count
  }
  public mutating func applyStreamBatch(_ increments: [StreamIncrement], in rows: inout [TranscriptItem]) {
    guard !increments.isEmpty else { return }
    var runKind = increments[0].kind
    var runText = increments[0].text
    var runTurn = increments[0].turn
    for increment in increments.dropFirst() {
      if increment.kind == runKind {
        runText += increment.text
        if runTurn == nil { runTurn = increment.turn }
        continue
      }
      if !runText.isEmpty { appendStreaming(in: &rows, kind: runKind, text: runText, turn: runTurn) }
      runKind = increment.kind
      runText = increment.text
      runTurn = increment.turn
    }
    if !runText.isEmpty { appendStreaming(in: &rows, kind: runKind, text: runText, turn: runTurn) }
  }
  public mutating func applyToolCallDelta(
    in rows: inout [TranscriptItem],
    callID: String,
    name: String,
    argumentsDelta: String,
    turn: Int? = nil
  ) {
    ensureValid(for: rows)
    if !callID.isEmpty, let idx = callIndices[callID], idx < rows.count,
       rows[idx].kind == .toolCall, rows[idx].callID == callID {
      rows.applyToolCallDeltaAt(index: idx, callID: callID, name: name, argumentsDelta: argumentsDelta, turn: turn)
      return
    }
    settleStreamingRows(in: &rows)
    rows.appendNewToolCall(callID: callID, name: name, argumentsDelta: argumentsDelta, turn: turn)
    if !callID.isEmpty { callIndices[callID] = rows.count - 1 }
    indexedCount = rows.count
  }
  public mutating func applyToolResultDelta(
    in rows: inout [TranscriptItem],
    callID: String,
    output: String,
    isError: Bool,
    meta: JSONValue?,
    turn: Int? = nil
  ) {
    ensureValid(for: rows)
    settleStreamingRows(in: &rows)
    if !callID.isEmpty, let idx = callIndices[callID], idx < rows.count,
       rows[idx].kind == .toolCall, rows[idx].callID == callID {
      rows[idx] = rows[idx].attaching(result: output, isError: isError, meta: meta)
      if rows[idx].turn == nil { rows[idx].turn = turn }
      return
    }
    rows.applyToolResultDelta(callID: callID, output: output, isError: isError, meta: meta, turn: turn)
    indexedCount = rows.count
  }
}
