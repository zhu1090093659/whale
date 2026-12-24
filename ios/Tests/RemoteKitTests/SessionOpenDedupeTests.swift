import Foundation
import Testing
@testable import RemoteKit
private actor SnapshotCountingHost: SessionReadTransport {
  private var asked = 0
  private var remainingFailures: Int
  private let delay: Duration
  private let rows: [(seq: Int, text: String)]
  init(rows: [(seq: Int, text: String)] = [(1, "hello")], delay: Duration = .milliseconds(80), failures: Int = 0) {
    self.rows = rows
    self.delay = delay
    self.remainingFailures = failures
  }
  func snapshotCount() -> Int { asked }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    guard method == ProtocolV1.Method.sessionSnapshot else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: "\(method) is not served by this fixture")) }
    asked += 1
    try? await Task.sleep(for: delay)
    if remainingFailures > 0 {
      remainingFailures -= 1
      throw BridgeRequestFailure.timeout(method: method)
    }
    return .object([
      "turns": .array([.object(["entries": .array(rows.map { row in
        .object(["seq": .int(row.seq), "time": .double(1_760_000_000_000 + Double(row.seq)), "type": .string("user/message"), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string(row.text)])])])])
      })])]),
      "lastSeq": .int(rows.last?.seq ?? 0),
    ])
  }
}
@MainActor
private func makeStore(_ host: SnapshotCountingHost, cache: TranscriptCache? = nil) -> SessionStore { makeTestStore(cache: cache, readTransport: host) }
@Suite("One open per session") struct SessionOpenDedupeTests {
  @Test("a second open of the same session, while the first is running, sends no frame") @MainActor func overlappingOpensCollapse() async {
    let host = SnapshotCountingHost()
    let store = makeStore(host)
    await store.adoptLink(.live(paired: true))
    async let first: Void = store.open(sessionID: "s1")
    async let second: Void = store.open(sessionID: "s1")
    _ = await (first, second)
    #expect(await host.snapshotCount() == 1, "the baseline was asked for twice")
    #expect(store.transcript.map(\.text) == ["hello"])
  }
  @Test("a different session is not deduplicated away") @MainActor func differentSessionStillOpens() async {
    let host = SnapshotCountingHost()
    let store = makeStore(host)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await store.open(sessionID: "s2")
    #expect(await host.snapshotCount() == 2)
    #expect(store.selectedSessionID == "s2")
  }
}
@Suite("Cached prefix survives a baseline") struct CachedBaselineTests {
  @Test("a baseline keeps the cached rows older than its own window") @MainActor func baselineKeepsOlderCachedRows() async throws {
    let directory = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("whale-cache-\(UUID().uuidString)", isDirectory: true)
    let cache = try TranscriptCache(path: directory.appendingPathComponent("c.sqlite"))
    var older = TranscriptItem(kind: .user, text: "older-1")
    older.seq = 1
    var older2 = TranscriptItem(kind: .assistant, text: "older-2")
    older2.seq = 2
    try cache.save(CachedTranscript(sessionID: "s1", lastSeq: 2, hostUpdatedAt: 0, savedAt: Date().timeIntervalSince1970, items: [older, older2]))
    let host = SnapshotCountingHost(rows: [(10, "new-1"), (11, "new-2")], delay: .milliseconds(1))
    let store = makeStore(host, cache: cache)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcript.map(\.text) == ["older-1", "older-2", "new-1", "new-2"])
    #expect(store.canLoadOlderHistory)
    try? FileManager.default.removeItem(at: directory)
  }
  @Test("a baseline with no cached rows behind it is exactly itself") @MainActor func noCacheMeansNoPrefix() async {
    let host = SnapshotCountingHost(rows: [(10, "new-1")], delay: .milliseconds(1))
    let store = makeStore(host)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcript.map(\.text) == ["new-1"])
  }
}
@Suite("A baseline that did not arrive") struct SnapshotFailureTests {
  @Test("a timed-out baseline leaves a state the body can draw") @MainActor func timeoutLeavesADrawableState() async {
    let host = SnapshotCountingHost(delay: .milliseconds(1), failures: 1)
    let store = makeStore(host)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcript.isEmpty)
    #expect(store.historyStatus == .failed)
    #expect(store.historyExplanation == nil)
    #expect(TranscriptRender.body(rowCount: store.transcript.count, status: store.historyStatus, explanation: store.historyExplanation, emptyByDesign: store.emptyByDesign) == .empty(.didNotArrive))
  }
  @Test("the retry asks again, and two asks in one beat are still one baseline") @MainActor func retryAfterFailureIsOneBaselinePerBeat() async {
    let host = SnapshotCountingHost(delay: .milliseconds(60), failures: 1)
    let store = makeStore(host)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.historyStatus == .failed)
    #expect(await host.snapshotCount() == 1)
    async let first: Void = store.open(sessionID: "s1")
    async let second: Void = store.open(sessionID: "s1")
    _ = await (first, second)
    #expect(await host.snapshotCount() == 2, "the retry was asked for twice")
    #expect(store.transcript.map(\.text) == ["hello"])
    #expect(store.historyStatus == .ready)
    #expect(TranscriptRender.body(rowCount: store.transcript.count, status: store.historyStatus, explanation: store.historyExplanation, emptyByDesign: store.emptyByDesign) == .rows)
  }
  @Test("the empty body's order: a sentence about the session outranks a request that failed") func emptyBodyOrder() {
    let sentence = "A subagent's history lives with the session it was spawned from."
    #expect(TranscriptRender.body(rowCount: 0, status: .unavailable, explanation: sentence, emptyByDesign: false) == .empty(.unreadable(sentence)))
    #expect(TranscriptRender.body(rowCount: 0, status: .loading, explanation: nil, emptyByDesign: false) == .empty(.loading))
    #expect(TranscriptRender.body(rowCount: 0, status: .ready, explanation: nil, emptyByDesign: false) == .empty(.nothingYet))
    #expect(TranscriptRender.body(rowCount: 0, status: .ready, explanation: nil, emptyByDesign: true) == .empty(.emptyByDesign))
    #expect(TranscriptRender.body(rowCount: 0, status: .unavailable, explanation: nil, emptyByDesign: false) == .empty(.didNotArrive))
    #expect(TranscriptRender.body(rowCount: 3, status: .failed, explanation: nil, emptyByDesign: false) == .rows)
  }
}
