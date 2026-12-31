import Foundation
import Testing
@testable import RemoteKit
private func durableEntry(_ seq: Int) -> JSONValue {
  .object(["seq": .int(seq), "time": .int(1_760_000_000_000 + seq), "type": .string("user/message"), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string("entry \(seq)")])]), "turn": .int((seq - 1) / 100 + 1)])])
}
actor FakeSessionHost: SessionReadTransport {
  enum Serving: Sendable, Equatable {
    case everything
    case noDeepMethod
    case deepEndpointMissing
    case noHistoryMethod
  }
  struct Call: Sendable, Equatable {
    let method: String
    let sessionID: String
    let before: JSONValue?
    let maxBytes: Int?
    let served: [Int]
  }
  let count: Int
  let newestPage: Int
  let pageSize: Int
  let serving: Serving
  private(set) var calls: [Call] = []
  init(count: Int, newestPage: Int, pageSize: Int, serving: Serving = .everything) {
    self.count = count
    self.newestPage = newestPage
    self.pageSize = pageSize
    self.serving = serving
  }
  func calls(of method: String) -> [Call] { calls.filter { $0.method == method } }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    let sessionID = payload["sessionId"]?.stringValue ?? ""
    let before = payload["before"]
    let watermark = before?.intValue
    let maxBytes = payload["maxBytes"]?.intValue
    if method == ProtocolV1.Method.sessionSnapshot {
      let newest = max(1, count - newestPage + 1)
      let seqs = Array(newest...count)
      calls.append(Call(method: method, sessionID: sessionID, before: before, maxBytes: maxBytes, served: seqs))
      return .object(["lastSeq": .int(count), "hasMore": .bool(true), "turns": .array([.object(["entries": .array(seqs.map(durableEntry))])])])
    }
    let servesDeep = serving == .everything
    let servesLegacy = serving == .everything || serving == .noDeepMethod || serving == .deepEndpointMissing
    let served: [Int]
    if method == ProtocolV1.Method.sessionHistoryDeep, servesDeep {
      served = page(before: watermark)
    } else if method == ProtocolV1.Method.sessionHistory, servesLegacy {
      served = page(before: watermark)
    } else {
      calls.append(Call(method: method, sessionID: sessionID, before: before, maxBytes: maxBytes, served: []))
      let code = serving == .deepEndpointMissing ? "gateway/invocation-unavailable" : ProtocolV1.Code.unknownMethod
      throw BridgeRequestFailure.refused(BridgeFailure(code: code, message: "\(method) is not served by this fixture"))
    }
    calls.append(Call(method: method, sessionID: sessionID, before: before, maxBytes: maxBytes, served: served))
    let more = (served.first ?? 1) > 1
    var answer: [String: JSONValue] = ["turns": .array([.object(["entries": .array(served.map(durableEntry))])]), "hasMore": .bool(more)]
    if more, let next = served.first { answer["nextBefore"] = .int(next) }
    return .object(answer)
  }
  private func page(before: Int?) -> [Int] {
    let newest = before.map { min(count, $0 - 1) } ?? count
    guard newest >= 1 else { return [] }
    return Array(max(1, newest - pageSize + 1)...newest)
  }
}
@Suite("session.history.deep codec") struct DeepHistoryCodecTests {
  @Test("a deep request names the deep method and carries the unchanged page budget") func requestShape() throws {
    let newest = SessionHistory.request(sessionID: "s1", before: nil)
    #expect(newest["before"] == nil)
    #expect(newest["maxBytes"] == .int(SessionHistory.historyPageBytes))
    let newestFrame = try Envelope.request(id: 7, method: ProtocolV1.Method.sessionHistoryDeep, payload: newest)
    #expect(newestFrame == #"{"id":7,"m":"session.history.deep","p":{"includeWork":true,"maxBytes":2097152,"sessionId":"s1"},"t":"req"}"#)
    print("DEEP-FRAME(newest): \(newestFrame)")
    let older = SessionHistory.request(sessionID: "s1", before: .int(41))
    #expect(older["before"] == .int(41))
    let frame = try Envelope.request(id: 8, method: ProtocolV1.Method.sessionHistoryDeep, payload: older)
    #expect(frame == #"{"id":8,"m":"session.history.deep","p":{"before":41,"includeWork":true,"maxBytes":2097152,"sessionId":"s1"},"t":"req"}"#)
    print("DEEP-FRAME(before): \(frame)")
    #expect(SessionHistory.baselinePageBytes == 1536 * 1024)
    #expect(SessionHistory.historyPageBytes == 2 * 1024 * 1024)
    #expect(HistoryMethod.deep.method == ProtocolV1.Method.sessionHistoryDeep)
    #expect(HistoryMethod.deep.method == "session.history.deep")
    #expect(HistoryMethod.legacy.method == ProtocolV1.Method.sessionHistory)
    #expect(HistoryMethod.legacy.method == "session.history")
  }
  @Test("a deep page is decoded by the one page decoder, data.turn included") func pageDecodesThroughTheSameRenderer() {
    let entry = JSONValue.object(["seq": .int(12), "time": .int(1_760_000_000_012), "type": .string("user/message"), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string("hello")])]), "turn": .int(3)])])
    let page = SessionHistory.page(from: .object(["turns": .array([.object(["entries": .array([entry])])]), "nextBefore": .int(12), "hasMore": .bool(true)]))
    #expect(page.items.count == 1)
    #expect(page.items.first?.text == "hello")
    #expect(page.items.first?.turn == 3)
    #expect(page.items.first?.time == 1_760_000_000_012)
    #expect(page.nextBefore == .int(12))
    #expect(page.hasMore)
    #expect(page.unknownTypes.isEmpty)
  }
  @Test("hello keeps the deep capability in its own slot, with agents.v1 and approvals.v1 appended after it") func helloDeclaresDeepHistory() throws {
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(ProtocolV1.deepHistoryCapability == "session.deep-history.v1")
    #expect(ProtocolV1.clientCapabilities.dropLast(30).last == ProtocolV1.deepHistoryCapability)
    #expect(ProtocolV1.clientCapabilities.count == 39)
    #expect(text.contains(#""cap":["session.stream.v1","session.snapshot.trim.v1","session.snapshot.page.v1","questions.v1","board.v1","subagent.thread.v1","jobs.v1","delta.v1","session.deep-history.v1","agents.v1","approvals.v1","frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"#))
    #expect(ProtocolV1.clientCapabilities.contains(ProtocolV1.snapshotTrimCapability))
    #expect(ProtocolV1.clientCapabilities.contains(ProtocolV1.snapshotPageCapability))
    print("HELLO-FRAME: \(text)")
  }
}
@Suite("HistoryPager methods") struct HistoryPagerMethodTests {
  private func page(_ texts: [String], next: JSONValue?, hasMore: Bool) -> SessionHistory.Page {
    var entries: [JSONValue] = texts.enumerated().map { index, text in
      .object(["seq": .int(index + 1), "type": .string("user/message"), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string(text)])])])])
    }
    var payload: [String: JSONValue] = ["turns": .array([.object(["entries": .array(entries)])]), "hasMore": .bool(hasMore)]
    if let next { payload["nextBefore"] = next }
    return SessionHistory.page(from: .object(payload))
  }
  @Test("the deep method is opt-in, and the default is the method this client already sent") func methodStartsWhereGiven() {
    #expect(HistoryPager(oldestCursor: .int(50), hasMore: true).method == .legacy)
    #expect(HistoryPager(oldestCursor: .int(50), hasMore: true, method: .deep).method == .deep)
  }
  @Test("unknown-method against deep drops to session.history for the same cursor, once") func deepFallsBackOnce() {
    var pager = HistoryPager(oldestCursor: .int(50), hasMore: true, method: .deep)
    #expect(pager.beginNextPage() == .int(50))
    pager.fail(unsupported: true)
    #expect(pager.method == .legacy)
    #expect(pager.unsupported == false)
    #expect(pager.hasMore)
    #expect(pager.beginNextPage() == .int(50))
    pager.fail(unsupported: true)
    #expect(pager.unsupported)
    #expect(pager.hasMore == false)
    #expect(pager.beginNextPage() == nil)
  }
  @Test("a deep page that lands keeps the walk on the deep method") func deepPageContinuesOnDeep() {
    var pager = HistoryPager(oldestCursor: .int(50), hasMore: true, method: .deep)
    #expect(pager.beginNextPage() == .int(50))
    let rows = pager.accept(page(["a"], next: .int(30), hasMore: true))
    #expect(rows.map(\.text) == ["a"])
    #expect(pager.method == .deep)
    #expect(pager.beginNextPage() == .int(30))
  }
  @Test("a deep failure that is not unknown-method keeps the method and the cursor") func deepFailureKeepsTheMethod() {
    var pager = HistoryPager(oldestCursor: .int(50), hasMore: true, method: .deep)
    _ = pager.beginNextPage()
    pager.fail()
    #expect(pager.method == .deep)
    #expect(pager.beginNextPage() == .int(50))
  }
}
@MainActor
private func makeStore(host: FakeSessionHost, log: EventLog) -> SessionStore { makeTestStore(log: log, readTransport: host) }
private actor HistoryWindowHost: SessionReadTransport {
  let hasOlderMessage: Bool
  private(set) var before: [Int] = []
  init(hasOlderMessage: Bool) { self.hasOlderMessage = hasOlderMessage }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    if method == ProtocolV1.Method.sessionSnapshot {
      return .object(["lastSeq": .int(45), "hasMore": .bool(false),
                      "turns": .array([.object(["entries": .array([durableEntry(42)])])])])
    }
    let cursor = payload["before"]?.intValue ?? -1
    before.append(cursor)
    if hasOlderMessage {
      return .object(["hasMore": .bool(false), "turns": .array([.object(["entries": .array([durableEntry(7)])])])])
    }
    if cursor == 42 {
      let setup = JSONValue.object(["seq": .int(12), "type": .string("turn/start"), "data": .object([:])])
      return .object(["hasMore": .bool(true), "nextBefore": .int(12),
                      "turns": .array([.object(["entries": .array([setup])])])])
    }
    return .object(["hasMore": .bool(false), "turns": .array([])])
  }
}

@Suite("Deep history walk") struct DeepHistoryWalkTests {
  @Test func deepCapabilityAloneDoesNotShowEarlierMessages() {
    let start = HistoryPagerStart.initial(hostServesDeep: true, hostHasMore: false, budgetLimited: false)
    #expect(!start.hasMore)
    #expect(start.basis == .deepCheck)
    #expect(HistoryPagerStart.initial(hostServesDeep: true, hostHasMore: true, budgetLimited: false).hasMore)
    #expect(HistoryPagerStart.initial(hostServesDeep: false, hostHasMore: nil, budgetLimited: false).hasMore)
    let first = HistoryPager(oldestCursor: .int(0), hasMore: false, method: .deep, checkDeep: true)
    #expect(!first.needsCheck)
  }
  @Test @MainActor func setupRecordsBeforeTheFirstMessageDoNotOfferPagination() async {
    let host = HistoryWindowHost(hasOlderMessage: false)
    let store = makeTestStore(readTransport: host)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.deepHistoryCapability])
    await store.open(sessionID: "s1")
    #expect(!store.canLoadOlderHistory)
    await store.loadEntireHistory()
    #expect(await host.before == [42, 12])
    #expect(!store.canLoadOlderHistory)
    #expect(store.olderHistoryNote == nil)
    #expect(store.transcript.map(\.text) == ["entry 42"])
  }
  @Test @MainActor func checkingTheWindowDoesNotConsumeTheFirstOlderMessage() async {
    let host = HistoryWindowHost(hasOlderMessage: true)
    let store = makeTestStore(readTransport: host)
    store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.deepHistoryCapability])
    await store.open(sessionID: "s1")
    #expect(store.transcript.map(\.text) == ["entry 42"])
    await store.loadEntireHistory()
    #expect(await host.before == [42, 42])
    #expect(store.transcript.map(\.text) == ["entry 7", "entry 42"])
    #expect(!store.canLoadOlderHistory)
  }
  @Test("a 1122-entry session is walked to its first entry in nine pages") @MainActor func walksToTheFirstEntry() async {
    let host = FakeSessionHost(count: 1122, newestPage: 122, pageSize: 120)
    let store = makeStore(host: host, log: EventLog())
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcript.count == 122)
    await store.loadEntireHistory()
    let deep = await host.calls(of: ProtocolV1.Method.sessionHistoryDeep)
    let legacy = await host.calls(of: ProtocolV1.Method.sessionHistory)
    print("DEEP-WALK: \(deep.count) deep page(s), \(legacy.count) legacy page(s), \(store.transcript.count) row(s)")
    let baseline = await host.calls(of: ProtocolV1.Method.sessionSnapshot)
    #expect(baseline.count == 1)
    #expect(baseline.first?.sessionID == "s1")
    #expect(baseline.first?.before == nil)
    #expect(baseline.first?.maxBytes == SessionHistory.baselinePageBytes)
    #expect(deep.count <= 10)
    #expect(deep.count == 9)
    #expect(legacy.isEmpty)
    #expect(store.transcript.count == 1122)
    #expect(store.transcript.map(\.text) == (1...1122).map { "entry \($0)" })
    #expect(store.canLoadOlderHistory == false)
    let watermarks = deep.compactMap { $0.before?.intValue }
    #expect(watermarks.count == deep.count)
    #expect(watermarks.first == 1001)
    #expect(zip(watermarks, watermarks.dropFirst()).allSatisfy { pair in pair.0 > pair.1 })
    #expect(deep.allSatisfy { $0.sessionID == "s1" && $0.maxBytes == SessionHistory.historyPageBytes })
    let served = deep.map(\.served)
    #expect(served.allSatisfy { page in page.isEmpty || page.count == page.last! - page.first! + 1 })
    #expect(zip(served, served.dropFirst()).allSatisfy { pair in
      (pair.0.first ?? 0) > (pair.1.last ?? 0)
    })
    print("DEEP-WATERMARKS: \(watermarks)")
  }
  @Test("two pages and the baseline join without a repeated or a missing entry") @MainActor func pagesJoinCleanly() async {
    let host = FakeSessionHost(count: 7, newestPage: 2, pageSize: 2)
    let store = makeStore(host: host, log: EventLog())
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcript.map(\.text) == ["entry 6", "entry 7"])
    await store.loadEntireHistory()
    let deep = await host.calls(of: ProtocolV1.Method.sessionHistoryDeep)
    print("DEEP-PAGES: \(deep.map(\.served)) watermarks=\(deep.compactMap { $0.before?.intValue })")
    #expect(deep.map(\.served) == [[4, 5], [2, 3], [1]])
    #expect(deep.compactMap { $0.before?.intValue } == [6, 4, 2])
    #expect(store.transcript.map(\.text) == (1...7).map { "entry \($0)" })
    #expect(store.canLoadOlderHistory == false)
  }
  @Test("a host without the deep method is walked through session.history, recorded once") @MainActor func fallsBackToTheLegacyMethod() async throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent("whale-deep-history-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let log = EventLog(fileStem: "deep", documents: directory)
    let host = FakeSessionHost(count: 300, newestPage: 50, pageSize: 50, serving: .noDeepMethod)
    let store = makeStore(host: host, log: log)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await store.loadEntireHistory()
    let deep = await host.calls(of: ProtocolV1.Method.sessionHistoryDeep)
    let legacy = await host.calls(of: ProtocolV1.Method.sessionHistory)
    print("DEEP-FALLBACK: deep=\(deep.count) legacy=\(legacy.count) rows=\(store.transcript.count) note=\(String(describing: store.olderHistoryNote))")
    #expect(deep.count == 1)
    #expect(legacy.count == 5)
    #expect(store.transcript.count == 300)
    #expect(store.transcript.map(\.text) == (1...300).map { "entry \($0)" })
    #expect(store.olderHistoryNote == nil)
    #expect(store.canLoadOlderHistory == false)
    #expect(legacy.allSatisfy { $0.sessionID == "s1" && $0.maxBytes == SessionHistory.historyPageBytes })
    await store.open(sessionID: "s1")
    await store.loadEntireHistory()
    let deepAfterReopen = await host.calls(of: ProtocolV1.Method.sessionHistoryDeep)
    print("DEEP-FALLBACK(reopen): deep=\(deepAfterReopen.count) rows=\(store.transcript.count)")
    #expect(deepAfterReopen.count == 1)
    #expect(store.transcript.count == 300)
    let text = try String(contentsOf: log.fileURL, encoding: .utf8)
    let lines = text.split(separator: "\n").filter { $0.contains("session.history.deep -> unknown-method") }
    print("DEEP-DEGRADATION-LINE: \(lines.count) line(s); \(lines.first ?? "")")
    #expect(lines.count == 1)
  }
  @Test("a host that serves neither method says so once and stops asking") @MainActor func bothMethodsMissingStops() async {
    let host = FakeSessionHost(count: 60, newestPage: 10, pageSize: 10, serving: .noHistoryMethod)
    let store = makeStore(host: host, log: EventLog())
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await store.loadEntireHistory()
    let deep = await host.calls(of: ProtocolV1.Method.sessionHistoryDeep)
    let legacy = await host.calls(of: ProtocolV1.Method.sessionHistory)
    print("DEEP-NEITHER: deep=\(deep.count) legacy=\(legacy.count) note=\(String(describing: store.olderHistoryNote))")
    #expect(deep.count == 1)
    #expect(legacy.count == 1)
    #expect(store.transcript.count == 10)
    #expect(store.canLoadOlderHistory == false)
    #expect(store.olderHistoryNote == "Older history isn't available from this host")
    #expect(store.olderHistoryFailed == false)
    let asked = await host.calls
    await store.loadOlderHistory()
    let askedAgain = await host.calls
    #expect(askedAgain.count == asked.count)
    #expect(store.olderHistoryNote == "Older history isn't available from this host")
    #expect(store.olderHistoryFailed == false)
  }
  @Test("an Alpha deep endpoint withdrawal falls back to the same legacy cursor") @MainActor func alphaDeepEndpointFallsBack() async {
    let host = FakeSessionHost(count: 12, newestPage: 2, pageSize: 5, serving: .deepEndpointMissing)
    let store = makeStore(host: host, log: EventLog())
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await store.loadEntireHistory()
    let deep = await host.calls(of: ProtocolV1.Method.sessionHistoryDeep)
    let legacy = await host.calls(of: ProtocolV1.Method.sessionHistory)
    #expect(deep.count == 1)
    #expect(legacy.map(\.served) == [[6, 7, 8, 9, 10], [1, 2, 3, 4, 5]])
    #expect(legacy.compactMap { $0.before?.intValue } == [11, 6])
    #expect(store.transcript.map(\.text) == (1...12).map { "entry \($0)" })
    #expect(store.olderHistoryNote == nil)
    #expect(store.canLoadOlderHistory == false)
  }
}
