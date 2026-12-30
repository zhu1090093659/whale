import Foundation
import Testing
@testable import RemoteKit
private enum SnapshotEntry: Sendable {
  case message(String)
  case toolCall(callID: String, name: String, arguments: String)
  case toolResult(callID: String, text: String, isError: Bool)
  case catalog(childID: String, callID: String?, label: String?, mode: String?)
  func json(seq: Int, time: Double) -> JSONValue {
    switch self {
    case .message(let text):
      return .object(["seq": .int(seq), "time": .double(time), "type": .string("user/message"), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string(text)])])])])
    case .toolCall(let callID, let name, let arguments):
      return .object(["seq": .int(seq), "time": .double(time), "type": .string("tool/call"), "data": .object(["callId": .string(callID), "name": .string(name), "arguments": .string(arguments)])])
    case .toolResult(let callID, let text, let isError):
      return .object(["seq": .int(seq), "time": .double(time), "type": .string("tool/result"), "data": .object(["message": .object(["toolCallId": .string(callID), "isError": .bool(isError), "content": .array([.object(["type": .string("text"), "text": .string(text)])])])])])
    case .catalog(let childID, let callID, let label, let mode):
      var data: [String: JSONValue] = ["version": .int(0), "childId": .string(childID)]
      if let callID { data["callId"] = .string(callID) }
      if let label { data["label"] = .string(label) }
      if let mode { data["mode"] = .string(mode) }
      return .object(["seq": .int(seq), "time": .double(time), "type": .string("subagent/catalog"), "data": .object(data)])
    }
  }
}
private actor SnapshotSinceHost: SessionReadTransport {
  struct Call: Sendable, Equatable {
    let method: String
    let sessionID: String
    let maxBytes: Int?
    let sinceSeq: Int?
  }
  private struct Row: Sendable {
    var seq: Int
    var entry: SnapshotEntry
  }
  static let primarySessionID = "s1"
  private var rows: [Row]
  private var otherSessions: [String: [Row]] = [:]
  private var windowStart: Int = 1
  let servesIncrement: Bool
  let answersWithMode: Bool
  private var recorded: [Call] = []
  init(_ entries: [SnapshotEntry], servesIncrement: Bool = true, answersWithMode: Bool = true) {
    self.rows = entries.enumerated().map { Row(seq: $0.offset + 1, entry: $0.element) }
    self.servesIncrement = servesIncrement
    self.answersWithMode = answersWithMode
  }
  func calls(of method: String) -> [Call] { recorded.filter { $0.method == method } }
  func append(_ entry: SnapshotEntry) { rows.append(Row(seq: (rows.last?.seq ?? 0) + 1, entry: entry)) }
  func seed(_ entries: [SnapshotEntry], for sessionID: String) {
    otherSessions[sessionID] = entries.enumerated().map { Row(seq: $0.offset + 1, entry: $0.element) }
  }
  func rollWindow(toSeq seq: Int) { windowStart = seq }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    let sessionID = payload["sessionId"]?.stringValue ?? ""
    let since = payload["sinceSeq"]?.intValue
    recorded.append(Call(method: method, sessionID: sessionID, maxBytes: payload["maxBytes"]?.intValue, sinceSeq: since))
    guard method == ProtocolV1.Method.sessionSnapshot else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: "\(method) is not served by this fixture")) }
    let table = sessionID == Self.primarySessionID ? rows : (otherSessions[sessionID] ?? [])
    let window = table.filter { $0.seq >= windowStart }
    let lastSeq = table.last?.seq ?? 0
    guard let since, servesIncrement, answersWithMode else { return .object(["turns": turns(window), "lastSeq": .int(lastSeq)]) }
    let oldest = window.first?.seq
    if oldest == nil || oldest! <= since + 1 {
      let newer = window.filter { $0.seq > since }
      return .object(["turns": turns(newer), "lastSeq": .int(lastSeq), "mode": .string("since"), "reset": .bool(false)])
    }
    return .object(["turns": turns(window), "lastSeq": .int(lastSeq), "mode": .string("full"), "reset": .bool(true)])
  }
  private func turns(_ served: [Row]) -> JSONValue {
    guard !served.isEmpty else { return .array([]) }
    return .array([.object(["entries": .array(served.map {
      $0.entry.json(seq: $0.seq, time: 1_760_000_000_000 + Double($0.seq))
    })])])
  }
}
@MainActor
private func makeStore(_ host: SnapshotSinceHost, capabilities: Set<String>, cache: TranscriptCache? = nil) -> SessionStore {
  let store = makeTestStore(cache: cache, readTransport: host)
  store.hostCapabilitiesFixture = capabilities
  return store
}
@MainActor
private func reconnect(_ store: SessionStore) async {
  await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "socket was cut"))
  await store.adoptLink(.live(paired: true))
}
@Suite("Incremental snapshot wire") struct IncrementalSnapshotWireTests {
  @Test("hello keeps session.snapshot.since.v1 in its appended slot, with §21's fork behind it") func capabilityIsAppended() throws {
    #expect(ProtocolV1.snapshotSinceCapability == "session.snapshot.since.v1")
    #expect(ProtocolV1.minor == 1)
    #expect(ProtocolV1.clientCapabilities == [
      "session.stream.v1", "session.snapshot.trim.v1", "session.snapshot.page.v1",
      "questions.v1", "board.v1", "subagent.thread.v1", "jobs.v1", "delta.v1",
      "session.deep-history.v1", "agents.v1", "approvals.v1", "frame.deflate.v1",
      "session.snapshot.since.v1", "session.fork.v1", "commands.v1", "questions.list.v1",
      "workspace.v1", "session.admin.v1", "squads.v1", "push.v1", "usage.v1",
      "usage.stats.v1", "ui.v1", "ui.list.v1",
      "approvals.query.v1", "push.prefs.v1", "push.fcm.v1", "host.ops.v1",
      "jobs.output.v1", "jobs.kill.v1", "schedule.v1", "queue.v1",
      "queue.edit.v1", "search.v1", "session.file-references.v1", "prompt.file.v1",
      "files.read.v1", "diagnostics.v1", "terminal.v1",
    ])
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text.hasSuffix(#""frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"],"client":"ios/0.1","minor":1,"proto":1},"t":"req"}"#))
    print("HELLO-SINCE: \(text)")
  }
  @Test("a request without a cursor is exactly today's payload; a cursor adds one key") func requestKeepsItsShape() {
    #expect(SessionHistory.snapshotRequest(sessionID: "s1", maxBytes: 4096) == .object(["sessionId": .string("s1"), "includeWork": .bool(true), "maxBytes": .int(4096)]))
    #expect(SessionHistory.snapshotRequest(sessionID: "s1", maxBytes: 4096, sinceSeq: 41) == .object(["sessionId": .string("s1"), "includeWork": .bool(true), "maxBytes": .int(4096), "sinceSeq": .int(41)]))
  }
  @Test("only mode since, without reset, is an increment") func modeFallsBackToWhole() {
    #expect(SessionHistory.mode(inSnapshot: .object(["mode": .string("since"), "reset": .bool(false)])) == .since)
    #expect(SessionHistory.mode(inSnapshot: .object(["mode": .string("full"), "reset": .bool(true)])) == .full)
    #expect(SessionHistory.mode(inSnapshot: .object(["turns": .array([])])) == .full)
    #expect(SessionHistory.mode(inSnapshot: .object(["turns": .array([]), "lastSeq": .int(9)])) == .full)
    #expect(SessionHistory.mode(inSnapshot: .object(["mode": .string("since"), "reset": .bool(true)])) == .full)
  }
}
@Suite("Incremental snapshot merge") struct IncrementalSnapshotMergeTests {
  private func whole(_ entries: [SnapshotEntry], lastSeq: Int) -> JSONValue {
    .object([
      "turns": .array([.object(["entries": .array(entries.enumerated().map {
        $0.element.json(seq: $0.offset + 1, time: 1_760_000_000_000 + Double($0.offset + 1))
      })])]),
      "lastSeq": .int(lastSeq),
    ])
  }
  @Test("an increment plus its prefix is exactly what one whole render produces") func mergeEqualsOneWholeRender() {
    let entries: [SnapshotEntry] = [.message("hello"),.toolCall(callID: "call_1", name: "read", arguments: #"{"path":"a.txt"}"#),.toolResult(callID: "call_1", text: "file body", isError: false)]
    let prefix = SnapshotRenderer.render(whole(Array(entries.prefix(2)), lastSeq: 2)).items
    let increment = SnapshotRenderer.render(whole([entries[2]], lastSeq: 3), carriedCalls: SnapshotMerge.carriedCalls(in: prefix))
    let merged = SnapshotMerge.merged(prefix: prefix, appending: increment)
    let once = SnapshotRenderer.render(whole(entries, lastSeq: 3)).items
    #expect(merged.count == once.count)
    #expect(merged.map(\.kind) == once.map(\.kind))
    #expect(merged.map(\.text) == once.map(\.text))
    #expect(merged.map(\.callID) == once.map(\.callID))
    #expect(merged.last?.card == once.last?.card)
    #expect(merged.last?.kind == .toolCall)
    #expect(increment.items.isEmpty)
    #expect(increment.foldedResults.count == 1)
  }
  @Test("an increment with nothing newer adds no row") func emptyIncrementIsEmpty() {
    let prefix = SnapshotRenderer.render(.object(["turns": .array([.object(["entries": .array([SnapshotEntry.message("only").json(seq: 1, time: 1)])])]), "lastSeq": .int(1)])).items
    let increment = SnapshotRenderer.render(.object(["turns": .array([]), "lastSeq": .int(1)]))
    #expect(SnapshotMerge.merged(prefix: prefix, appending: increment) == prefix)
  }
}
@Suite("Incremental realign") struct IncrementalRealignTests {
  private static let serving: Set<String> = [ProtocolV1.snapshotSinceCapability]
  private func baselineThree() -> SnapshotSinceHost { SnapshotSinceHost([.message("one"), .message("two"), .message("three")]) }
  @Test("a first open sends no cursor; a reconnect realign sends the baseline's lastSeq") @MainActor func cursorOnlyOnRepair() async {
    let host = baselineThree()
    let store = makeStore(host, capabilities: Self.serving)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
    await reconnect(store)
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.count == 2)
    #expect(calls[0].sessionID == "s1")
    #expect(calls[0].maxBytes == SessionHistory.baselinePageBytes)
    #expect(calls[0].sinceSeq == nil)
    #expect(calls[1].sinceSeq == 3)
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
    #expect(store.aligning == false)
    #expect(store.historyStatus == .ready)
    await reconnect(store)
    let again = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(again.last?.sinceSeq == 3)
  }
  @Test("a since answer appends to the rows on screen and advances the cursor") @MainActor func sinceAppends() async {
    let host = baselineThree()
    let store = makeStore(host, capabilities: Self.serving)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await host.append(.message("four"))
    await host.append(.message("five"))
    await reconnect(store)
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four", "five"])
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.map(\.sinceSeq) == [nil, 3])
    await reconnect(store)
    let later = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(later.last?.sinceSeq == 5)
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four", "five"])
    print("SINCE-TRANSCRIPT: \(store.transcript.map(\.text))")
  }
  @Test("a since increment that carries a catalog entry still anchors the thread header") @MainActor func incrementCarriesACatalogAnchor() async {
    let call = "call_00_sinceAnchor"
    let child = "1aeb3698-095c-4287-aa08-sinceanchor"
    let host = SnapshotSinceHost([.message("dispatch the probe"),.toolCall(callID: call, name: "run_code", arguments: "{}")])
    let store = makeStore(host, capabilities: Self.serving)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.threads.threads.isEmpty)
    #expect(store.transcript.map(\.kind) == [.user, .toolCall])
    await host.append(.catalog(childID: child, callID: call, label: "Thread probe", mode: "continuable"))
    await reconnect(store)
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.map(\.sinceSeq) == [nil, 2])
    let anchored = store.threads.thread(forCall: call)
    #expect(anchored?.childID == child)
    #expect(anchored?.title == "Thread probe")
    #expect(anchored?.mode == "continuable")
    #expect(store.threads.threads.count == 1)
    #expect(store.transcript.map(\.kind) == [.user, .toolCall])
    #expect(store.transcript.last?.callID == call)
  }
  @Test("a reset answer replaces the transcript exactly as today") @MainActor func resetReplaces() async {
    let host = baselineThree()
    let store = makeStore(host, capabilities: Self.serving)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    for text in ["four", "five", "six", "seven"] { await host.append(.message(text)) }
    await host.rollWindow(toSeq: 5)
    await reconnect(store)
    #expect(store.transcript.map(\.text) == ["five", "six", "seven"])
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.last?.sinceSeq == 3)
  }
  @Test("an old host that advertises nothing is asked and applied exactly as today") @MainActor func oldHostIsUnchanged() async {
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")], servesIncrement: false)
    let store = makeStore(host, capabilities: [])
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await host.append(.message("four"))
    await reconnect(store)
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.map(\.sinceSeq) == [nil, nil])
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four"])
  }
  @Test("an answer without the new fields is applied as a whole baseline, never appended") @MainActor func answerWithoutFieldsReplaces() async {
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")], servesIncrement: true, answersWithMode: false)
    let store = makeStore(host, capabilities: Self.serving)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await host.append(.message("four"))
    await reconnect(store)
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.last?.sinceSeq == 3)
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four"])
  }
  @Test("rows a delta painted and the increment supersedes are rendered once") @MainActor func liveRowsAreNotDuplicated() async {
    let host = baselineThree()
    let store = makeStore(host, capabilities: Self.serving)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    store.apply(seq: 4, topic: ProtocolV1.Topic.sessionDelta, payload: .object(["sessionId": .string("s1"), "kind": .string("user-message"), "text": .string("four")]))
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four"])
    await host.append(.message("four"))
    await host.append(.message("five"))
    await reconnect(store)
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four", "five"])
  }
  @Test("an empty since answer leaves the transcript untouched and still settles") @MainActor func emptyIncrementChangesNothing() async {
    let host = baselineThree()
    let store = makeStore(host, capabilities: Self.serving)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    let before = store.transcript
    await reconnect(store)
    #expect(store.transcript == before)
    #expect(store.aligning == false)
    #expect(store.historyStatus == .ready)
    await host.append(.message("four"))
    await reconnect(store)
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four"])
  }
}
@Suite("Cursor from the disk") struct CursorFromDiskTests {
  private static let serving: Set<String> = [ProtocolV1.snapshotSinceCapability]
  @discardableResult
  private func seed(_ cache: TranscriptCache, entries: [SnapshotEntry], lastSeq: Int, sessionID: String = "s1") throws -> UUID? {
    let payload = JSONValue.object([
      "turns": .array([.object(["entries": .array(entries.enumerated().map {
        $0.element.json(seq: $0.offset + 1, time: 1_760_000_000_000 + Double($0.offset + 1))
      })])]),
      "lastSeq": .int(lastSeq),
    ])
    let items = SnapshotRenderer.render(payload).items
    let marker = items.last?.id
    try cache.save(CachedTranscript(sessionID: sessionID, lastSeq: lastSeq, marker: marker, hostUpdatedAt: 1, savedAt: 1, items: items))
    return marker
  }
  @MainActor
  private func awaitCachedRows(_ cache: TranscriptCache, _ sessionID: String) async -> Bool {
    for _ in 0..<200 {
      if let stored = try? cache.load(sessionID: sessionID),
         !stored.items.isEmpty, stored.marker != nil { return true }
      try? await Task.sleep(for: .milliseconds(10))
    }
    return false
  }
  @Test("a first open asks from the cursor the disk holds instead of the whole window") @MainActor func firstOpenUsesTheDiskCursor() async throws {
    let cache = try TranscriptCache(inMemory: true)
    try seed(cache, entries: [.message("one"), .message("two")], lastSeq: 2)
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")])
    let store = makeStore(host, capabilities: Self.serving, cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.count == 1)
    #expect(calls[0].sinceSeq == 2)
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
  }
  @Test("an increment that ends behind the cursor is read as a reset, cache and all") @MainActor func incrementBehindTheCursorResetsToTheWholeWindow() async throws {
    let cache = try TranscriptCache(inMemory: true)
    try seed(cache, entries: [.message("one"), .message("two"), .message("three"), .message("ghost")], lastSeq: 99)
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")])
    let store = makeStore(host, capabilities: Self.serving, cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.map(\.sinceSeq) == [99, nil])
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
    #expect(store.historyStatus == .ready)
    await host.append(.message("four"))
    await reconnect(store)
    let later = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(later.last?.sinceSeq == 3)
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four"])
  }
  @Test("a non-empty since increment persists merged rows with the new cursor and marker") @MainActor func incrementPersistsMergedRows() async throws {
    let cache = try TranscriptCache(inMemory: true)
    try seed(cache, entries: [.message("one"), .message("two"), .message("three")], lastSeq: 3)
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")])
    let store = makeStore(host, capabilities: Self.serving, cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await host.append(.message("four"))
    await reconnect(store)
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four"])
    for _ in 0..<200 {
      if let stored = try? cache.load(sessionID: "s1"), stored.lastSeq == 4, stored.items.count == 4 { break }
      try? await Task.sleep(for: .milliseconds(10))
    }
    let stored = try #require(try cache.load(sessionID: "s1"))
    #expect(stored.lastSeq == 4)
    #expect(stored.items == store.transcript)
    #expect(stored.marker == stored.items.last?.id)
  }
  @Test("a closed view reopens from the cursor the disk kept") @MainActor func closedViewKeepsTheCursor() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")])
    let store = makeStore(host, capabilities: Self.serving, cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(await awaitCachedRows(cache, "s1"))
    store.closeSession(sessionID: "s1")
    #expect(store.transcript.isEmpty)
    await host.append(.message("four"))
    await store.open(sessionID: "s1")
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.map(\.sinceSeq) == [nil, 3])
    #expect(store.transcript.map(\.text) == ["one", "two", "three", "four"])
  }
  @Test("a host that announces nothing is never sent a cursor, cache or not") @MainActor func oldHostIsNeverSentACursor() async throws {
    let cache = try TranscriptCache(inMemory: true)
    try seed(cache, entries: [.message("one"), .message("two")], lastSeq: 2)
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")], servesIncrement: false)
    let store = makeStore(host, capabilities: [], cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.count == 1)
    #expect(calls[0].sinceSeq == nil)
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
  }
  @Test("another session's open takes no cursor from the page before it") @MainActor func anotherSessionTakesNoCursor() async throws {
    let cache = try TranscriptCache(inMemory: true)
    try seed(cache, entries: [.message("one"), .message("two")], lastSeq: 2)
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")])
    await host.seed([.message("elsewhere")], for: "s2")
    let store = makeStore(host, capabilities: Self.serving, cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await store.open(sessionID: "s2")
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.map(\.sessionID) == ["s1", "s2"])
    #expect(calls.map(\.sinceSeq) == [2, nil])
    #expect(store.transcript.map(\.text) == ["elsewhere"])
  }
  @Test("a session that was paged past comes back to its own cursor, not the last page's") @MainActor func comingBackUsesItsOwnCursor() async throws {
    let cache = try TranscriptCache(inMemory: true)
    try seed(cache, entries: [.message("one"), .message("two")], lastSeq: 2)
    let host = SnapshotSinceHost([.message("one"), .message("two"), .message("three")])
    await host.seed([.message("elsewhere")], for: "s2")
    await host.seed([.message("third")], for: "s3")
    let store = makeStore(host, capabilities: Self.serving, cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(await awaitCachedRows(cache, "s1"))
    await store.open(sessionID: "s2")
    await store.open(sessionID: "s3")
    await store.open(sessionID: "s1")
    let calls = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(calls.map(\.sessionID) == ["s1", "s2", "s3", "s1"])
    #expect(calls.map(\.sinceSeq) == [2, nil, nil, 3])
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
  }
  @Test("a row a live delta painted carries no position, on screen or on disk") @MainActor func liveRowsCarryNoPosition() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let host = SnapshotSinceHost([.message("one"), .message("two")])
    let store = makeStore(host, capabilities: Self.serving, cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcript.compactMap(\.seq) == [1, 2])
    store.apply(seq: 41, topic: ProtocolV1.Topic.sessionDelta, payload: .object(["sessionId": .string("s1"), "kind": .string(ProtocolV1.DeltaKind.userMessage), "text": .string("three")]))
    store.apply(seq: 42, topic: ProtocolV1.Topic.sessionDelta, payload: .object(["sessionId": .string("s1"), "kind": .string(ProtocolV1.DeltaKind.toolCall), "callId": .string("call_1"), "name": .string("read"), "arguments": .string(#"{"path":"a.txt"}"#)]))
    store.apply(seq: 43, topic: ProtocolV1.Topic.sessionDelta, payload: .object(["sessionId": .string("s1"), "kind": .string(ProtocolV1.DeltaKind.userMessage), "text": .string("a word from the child"), "actor": .object(["kind": .string("agent"), "sourceKind": .string("agent-message"), "sessionId": .string("child-a")])]))
    let live = store.transcript.suffix(3)
    #expect(live.map(\.seq) == [nil, nil, nil])
    #expect(live.last?.task?.seqs == [])
    #expect(store.transcript.compactMap(\.seq) == [1, 2])
    store.apply(seq: 44, topic: ProtocolV1.Topic.sessionDelta, payload: .object(["sessionId": .string("s1"), "kind": .string(ProtocolV1.DeltaKind.turnEnd), "reason": .string("completed")]))
    for _ in 0..<200 {
      if let stored = try? cache.load(sessionID: "s1"), stored.items.count >= 5 { break }
      try? await Task.sleep(for: .milliseconds(10))
    }
    let stored = try #require(try cache.load(sessionID: "s1"))
    #expect(stored.items.count >= 5)
    #expect(stored.items.compactMap(\.seq) == [1, 2])
    #expect(stored.items.last?.task?.seqs == [])
  }
  @Test("only an increment that ends behind its cursor cannot be continued") func thePredicateHasOneShapeOfTrue() { func answer(_ mode: String?, _ reset: Bool?, _ lastSeq: Int?) -> JSONValue {
      var fields: [String: JSONValue] = [:]
      if let mode { fields["mode"] = .string(mode) }
      if let reset { fields["reset"] = .bool(reset) }
      if let lastSeq { fields["lastSeq"] = .int(lastSeq) }
      return .object(fields)
    }
    #expect(SessionHistory.incrementCannotContinue(sinceSeq: 9, inSnapshot: answer("since", false, 4)))
    #expect(!SessionHistory.incrementCannotContinue(sinceSeq: 4, inSnapshot: answer("since", false, 4)))
    #expect(!SessionHistory.incrementCannotContinue(sinceSeq: 4, inSnapshot: answer("since", false, 9)))
    #expect(SessionHistory.incrementCannotContinue(sinceSeq: 4, inSnapshot: answer("since", false, nil)))
    #expect(!SessionHistory.incrementCannotContinue(sinceSeq: 9, inSnapshot: answer("full", true, 3)))
    #expect(!SessionHistory.incrementCannotContinue(sinceSeq: 9, inSnapshot: answer(nil, nil, 3)))
    #expect(SessionHistory.lastSeq(inSnapshot: answer("since", false, 12)) == 12)
    #expect(SessionHistory.lastSeq(inSnapshot: answer("since", false, nil)) == nil)
  }
}
