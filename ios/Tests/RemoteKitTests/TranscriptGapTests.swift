import Foundation
import Testing
@testable import RemoteKit
private actor GapHost: SessionReadTransport {
  struct Call: Sendable, Equatable {
    let method: String
    let sinceSeq: Int?
    let maxBytes: Int?
  }
  nonisolated let viaRelay: Bool
  private var timeouts = 0
  private var entries: [String]
  private var windowStart = 1
  private var recorded: [Call] = []
  private var refusalsLeft = 0
  private var refusalCode = ProtocolV1.Code.snapshotTooLarge
  private var gateOpen = true
  private var held: [CheckedContinuation<Void, Never>] = []
  init(_ texts: [String], viaRelay: Bool = false) { self.entries = texts; self.viaRelay = viaRelay }
  func timeOut(_ count: Int) { timeouts = count }
  func calls() -> [Call] { recorded }
  func callCount() -> Int { recorded.count }
  func append(_ text: String) { entries.append(text) }
  func rollWindow(to seq: Int) { windowStart = seq }
  func refuse(_ times: Int, code: String = ProtocolV1.Code.snapshotTooLarge) {
    refusalsLeft = times
    refusalCode = code
  }
  func stopRefusing() { refusalsLeft = 0 }
  func closeGate() { gateOpen = false }
  func openGate() {
    gateOpen = true
    let waiting = held
    held = []
    for continuation in waiting { continuation.resume() }
  }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    let since = payload["sinceSeq"]?.intValue
    recorded.append(Call(method: method, sinceSeq: since, maxBytes: payload.int("maxBytes")))
    if timeouts > 0 {
      timeouts -= 1
      throw BridgeRequestFailure.timeout(method: method)
    }
    if !gateOpen {
      await withCheckedContinuation { held.append($0) }
    }
    if refusalsLeft > 0 {
      refusalsLeft -= 1
      throw BridgeRequestFailure.refused(BridgeFailure(code: refusalCode, message: "not now"))
    }
    guard method == ProtocolV1.Method.sessionSnapshot else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: "\(method) is not served here")) }
    let served = entries.enumerated().map { (seq: $0.offset + 1, text: $0.element) }.filter { $0.seq >= windowStart }
    let lastSeq = entries.count
    guard let since else { return .object(["turns": turns(served), "lastSeq": .int(lastSeq)]) }
    if let oldest = served.first?.seq, oldest > since + 1 { return .object(["turns": turns(served), "lastSeq": .int(lastSeq), "mode": .string("full"), "reset": .bool(true)]) }
    return .object(["turns": turns(served.filter { $0.seq > since }), "lastSeq": .int(lastSeq), "mode": .string("since"), "reset": .bool(false)])
  }
  private func turns(_ rows: [(seq: Int, text: String)]) -> JSONValue {
    guard !rows.isEmpty else { return .array([]) }
    return .array([.object(["entries": .array(rows.map { row in
      .object(["seq": .int(row.seq), "time": .double(1_760_000_000_000 + Double(row.seq)), "type": .string("user/message"), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string(row.text)])])])])
    })])])
  }
}
private final class NoCredentials: DeviceCredentialVault, @unchecked Sendable {
  func loadDeviceToken() throws -> String? { nil }
  func loadDeviceID() throws -> String? { nil }
  func saveDeviceToken(_ token: String, deviceID: String) throws {}
  func forgetDeviceCredentials() throws {}
}
@MainActor
private func makeStore(_ host: GapHost, capabilities: Set<String>, log: EventLog = EventLog()) -> SessionStore {
  let store = SessionStore(client: BridgeClient(configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!), log: log), log: log, secrets: SecretStore(service: "RemoteKitTests.transcriptGap"), credentialVault: NoCredentials(), cache: nil, launchCache: nil, readTransport: host)
  store.hostCapabilitiesFixture = capabilities
  store.baselineRetryDelays = [.milliseconds(1), .milliseconds(1)]
  return store
}
@MainActor
private func reconnect(_ store: SessionStore) async {
  await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "socket was cut"))
  await store.adoptLink(.live(paired: true))
}
private func waitForCalls(_ host: GapHost, _ count: Int) async throws {
  for _ in 0..<400 {
    if await host.callCount() >= count { return }
    try await Task.sleep(for: .milliseconds(5))
  }
  Issue.record("the host never saw \(count) request(s)")
}
private func lines(of log: EventLog) throws -> [String] {
  try String(contentsOf: log.fileURL, encoding: .utf8).split(separator: "\n").map(String.init)
}
private func temporaryDirectory(_ stem: String) throws -> URL {
  let directory = FileManager.default.temporaryDirectory.appendingPathComponent("whale-\(stem)-\(UUID().uuidString)", isDirectory: true)
  try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
  return directory
}
@Suite("Snapshot cursor") struct SnapshotCursorTests {
  @Test("the cursor is withheld for exactly three reasons, in one order") func decisionTable() {
    #expect(SnapshotCursor.decide(overlappingLoad: false, hostAnnouncesIncrement: true, heldSeq: 12) == .since(12))
    #expect(SnapshotCursor.decide(overlappingLoad: true, hostAnnouncesIncrement: true, heldSeq: 12) == .whole(.overlappingLoad))
    #expect(SnapshotCursor.decide(overlappingLoad: true, hostAnnouncesIncrement: false, heldSeq: nil) == .whole(.overlappingLoad))
    #expect(SnapshotCursor.decide(overlappingLoad: false, hostAnnouncesIncrement: false, heldSeq: 12) == .whole(.hostDoesNotAnnounce))
    #expect(SnapshotCursor.decide(overlappingLoad: false, hostAnnouncesIncrement: true, heldSeq: nil) == .whole(.noBaselineHeld))
  }
  @Test("two loads in flight: the second asks for the whole window, and the log names the overlap") @MainActor func overlapDegradesOnTheRecord() async throws {
    let directory = try temporaryDirectory("overlap")
    defer { try? FileManager.default.removeItem(at: directory) }
    let log = EventLog(fileStem: "transcript-gap-overlap", documents: directory)
    let host = GapHost(["one", "two", "three"])
    let store = makeStore(host, capabilities: [ProtocolV1.snapshotSinceCapability], log: log)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
    await host.closeGate()
    let first = Task { await reconnect(store) }
    try await waitForCalls(host, 2)
    let second = Task { await reconnect(store) }
    try await waitForCalls(host, 3)
    await host.openGate()
    await first.value
    await second.value
    let calls = await host.calls()
    #expect(calls.map(\.sinceSeq) == [nil, 3, nil])
    let why = try #require(try lines(of: log).first {
      $0.contains("SYNC snapshot(reconnect) asks for the whole window:")
    })
    #expect(why.contains("another load was still in flight"))
    print("OVERLAP-LINE: \(why)")
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
  }
  @Test("a host that announces nothing says so on the same line") @MainActor func oldHostSaysSo() async throws {
    let directory = try temporaryDirectory("old-host")
    defer { try? FileManager.default.removeItem(at: directory) }
    let log = EventLog(fileStem: "transcript-gap-old-host", documents: directory)
    let host = GapHost(["one", "two"])
    let store = makeStore(host, capabilities: [], log: log)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    await reconnect(store)
    let calls = await host.calls()
    #expect(calls.map(\.sinceSeq) == [nil, nil])
    let why = try #require(try lines(of: log).first {
      $0.contains("SYNC snapshot(reconnect) asks for the whole window:")
    })
    #expect(why.contains("the host does not announce an increment"))
    print("OLD-HOST-LINE: \(why)")
  }
}
@Suite("Baseline retry") struct BaselineRetryTests {
  @Test("Opening offline starts one paged follow on the first authenticated relay") @MainActor
  func openBeforeLive() async {
    let host = GapHost(["one"], viaRelay: true)
    let store = makeStore(host, capabilities: [ProtocolV1.snapshotPageCapability])
    await store.open(sessionID: "s1")
    #expect(await host.callCount() == 0)
    await store.adoptLink(.live(paired: true))
    let calls = await host.calls()
    #expect(calls.count == 1)
    #expect(calls.first?.maxBytes == 256 * 1024)
    #expect(store.transcript.first?.text == "one")
  }
  @Test("A relay timeout retries one small page, then uses one repair surface and keeps cached rows") @MainActor
  func transientReadRetry() async {
    let host = GapHost(["one"], viaRelay: true)
    let store = makeStore(host, capabilities: [ProtocolV1.snapshotPageCapability])
    await store.adoptLink(.live(paired: true))
    await host.timeOut(1)
    await store.open(sessionID: "s1")
    #expect(await host.callCount() == 2)
    let attempts = await host.calls()
    #expect(attempts.allSatisfy { $0.maxBytes == 256 * 1024 })
    #expect(store.historyStatus == .ready)
    await host.timeOut(2)
    await store.refreshTranscript()
    #expect(await host.callCount() == 4)
    #expect(store.transcript.first?.text == "one")
    #expect(store.errorMessage == nil)
    #expect(store.transcriptGap == .answerDidNotArrive)
    await store.adoptLink(.connecting)
    #expect(store.transcriptGap == nil)
    await store.adoptLink(.live(paired: true))
    #expect(store.historyStatus == .ready)
  }
  @Test("only snapshot-too-large is a refusal worth repeating") func transientRefusals() { func refused(_ code: String) -> BridgeRequestFailure { .refused(BridgeFailure(code: code, message: "x")) }
    #expect(SessionHistory.isTransientBaselineRefusal(refused(ProtocolV1.Code.snapshotTooLarge)))
    #expect(!SessionHistory.isTransientBaselineRefusal(refused(ProtocolV1.Code.snapshotUnavailable)))
    #expect(!SessionHistory.isTransientBaselineRefusal(BridgeRequestFailure.timeout(method: ProtocolV1.Method.sessionSnapshot)))
    #expect(!SessionHistory.isTransientBaselineRefusal(BridgeRequestFailure.notConnected))
  }
  @Test("a window that is too large now is asked for again, and lands") @MainActor func tooLargeIsRetried() async {
    let host = GapHost(["one", "two"])
    await host.refuse(2)
    let store = makeStore(host, capabilities: [])
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    let calls = await host.callCount()
    #expect(calls == 3)
    #expect(store.transcript.map(\.text) == ["one", "two"])
    #expect(store.historyStatus == .ready)
    #expect(store.transcriptGap == nil)
    print("RETRY-CALLS: \(calls)")
  }
  @Test("a refusal that never clears stops at the budget, and an empty page says so itself") @MainActor func tooLargeStopsAtTheBudget() async {
    let host = GapHost(["one", "two"])
    await host.refuse(9)
    let store = makeStore(host, capabilities: [])
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    let calls = await host.callCount()
    #expect(calls == 3)
    #expect(store.historyStatus == .failed)
    #expect(store.errorMessage != nil)
    #expect(store.transcriptGap == nil)
  }
  @Test("a host that has no answer this round is asked once, not three times") @MainActor func unavailableIsNotRetried() async {
    let host = GapHost(["one", "two"])
    await host.refuse(9, code: ProtocolV1.Code.snapshotUnavailable)
    let store = makeStore(host, capabilities: [])
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    let calls = await host.callCount()
    #expect(calls == 1)
    #expect(store.historyStatus == .failed)
  }
}
@Suite("Transcript gap") struct TranscriptGapTests {
  @Test("a repair that does not land leaves the rows on screen marked as behind") @MainActor func failedRepairMarksTheGap() async {
    let host = GapHost(["one", "two", "three"])
    let store = makeStore(host, capabilities: [])
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    #expect(store.transcriptGap == nil)
    await host.refuse(9, code: ProtocolV1.Code.snapshotUnavailable)
    await reconnect(store)
    #expect(store.transcript.map(\.text) == ["one", "two", "three"])
    #expect(store.transcriptGap == .answerDidNotArrive)
    await host.stopRefusing()
    await store.refreshTranscript()
    #expect(store.transcriptGap == nil)
    #expect(store.historyStatus == .ready)
  }
  @Test("a window that begins past the rows this phone held says so, and offers no retry") @MainActor func movedWindowMarksTheGap() async {
    let host = GapHost(["one", "two", "three"])
    let store = makeStore(host, capabilities: [ProtocolV1.snapshotSinceCapability])
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    for text in ["four", "five", "six", "seven"] { await host.append(text) }
    await host.rollWindow(to: 5)
    await reconnect(store)
    #expect(store.transcript.map(\.text) == ["five", "six", "seven"])
    #expect(store.transcriptGap == .hostWindowMovedPastRows)
    #expect(TranscriptRender.gap(.hostWindowMovedPastRows).action == nil)
    await reconnect(store)
    #expect(store.transcriptGap == .hostWindowMovedPastRows)
    #expect(store.transcript.map(\.text) == ["five", "six", "seven"])
    await store.open(sessionID: "s1")
    #expect(store.transcriptGap == nil)
    #expect(store.transcript.map(\.text) == ["five", "six", "seven"])
  }
  @Test("the two causes do not share a sentence, and only the repairable one has a control") func sentencesAreNotOne() {
    let repair = TranscriptRender.gap(.answerDidNotArrive)
    let gone = TranscriptRender.gap(.hostWindowMovedPastRows)
    #expect(repair.action == "Try again")
    #expect(gone.action == nil)
    #expect(repair.title != gone.title)
    #expect(repair.detail != gone.detail)
    print("GAP-COPY-1: \(repair.title) | \(repair.detail) | \(repair.action ?? "-")")
    print("GAP-COPY-2: \(gone.title) | \(gone.detail) | \(gone.action ?? "-")")
  }
}
