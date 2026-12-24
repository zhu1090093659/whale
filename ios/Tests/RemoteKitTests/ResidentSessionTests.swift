import Foundation
import Testing
@testable import RemoteKit
@Suite("A page pushed over keeps its rows") @MainActor struct ResidentSessionTests {
  actor Host: SessionReadTransport {
    struct Call: Sendable, Equatable {
      let method: String
      let sessionID: String
      let sinceSeq: Int?
    }
    private var table: [String: [(seq: Int, text: String)]] = [:]
    private var recorded: [Call] = []
    func seed(_ text: String, for sessionID: String) {
      var rows = table[sessionID] ?? []
      rows.append((seq: (rows.last?.seq ?? 0) + 1, text: text))
      table[sessionID] = rows
    }
    func snapshots(for sessionID: String) -> [Call] {
      recorded.filter { $0.method == ProtocolV1.Method.sessionSnapshot && $0.sessionID == sessionID }
    }
    func all() -> [Call] { recorded }
    func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
      let sessionID = payload["sessionId"]?.stringValue ?? ""
      recorded.append(Call(method: method, sessionID: sessionID, sinceSeq: payload["sinceSeq"]?.intValue))
      guard method == ProtocolV1.Method.sessionSnapshot else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: "\(method) is not served by this fixture")) }
      let rows = table[sessionID] ?? []
      let turns: JSONValue = rows.isEmpty ? .array([]) : .array([.object([
        "entries": .array(rows.map { row in
          .object(["seq": .int(row.seq), "time": .double(1_760_000_000_000 + Double(row.seq)), "type": .string("user/message"), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string(row.text)])])])])
        }),
      ])])
      return .object(["turns": turns, "lastSeq": .int(rows.last?.seq ?? 0), "hasMore": .bool(false)])
    }
  }
  private func makeStore(_ host: Host) async -> SessionStore {
    let store = makeTestStore(readTransport: host)
    store.hostCapabilitiesFixture = [ProtocolV1.snapshotSinceCapability]
    await store.adoptLink(.live(paired: true))
    return store
  }
  private func sendDelta(_ store: SessionStore, sessionID: String, seq: Int, kind: String, text: String) { store.apply(seq: seq, topic: ProtocolV1.Topic.sessionDelta, payload: .object(["sessionId": .string(sessionID), "kind": .string(kind), "text": .string(text)])) }
  private func texts(_ store: SessionStore) -> [String] { store.transcript.map(\.text) }
  @Test("the page underneath keeps eating its own frames while a child is on screen") func residencyKeepsTakingFrames() async {
    let host = Host()
    await host.seed("the line the parent ended on", for: "A")
    await host.seed("a child row", for: "B")
    let store = await makeStore(host)
    await store.open(sessionID: "A")
    let parentRows = store.transcript.count
    #expect(parentRows == 1)
    await store.open(sessionID: "B")
    #expect(store.selectedSessionID == "B")
    sendDelta(store, sessionID: "A", seq: 2, kind: ProtocolV1.DeltaKind.userMessage, text: "said while the child was open")
    sendDelta(store, sessionID: "A", seq: 3, kind: ProtocolV1.DeltaKind.text, text: " and the words after it")
    #expect(texts(store) == ["a child row"])
    await store.open(sessionID: "A")
    #expect(store.selectedSessionID == "A")
    #expect(texts(store).contains("said while the child was open"))
    #expect(texts(store).contains { $0.contains("and the words after it") })
    #expect(store.transcript.count > parentRows)
    #expect(store.historyStatus == .ready)
  }
  @Test("coming back is a restore, not a second baseline") func residencyRestoreAsksNothing() async {
    let host = Host()
    await host.seed("the line the parent ended on", for: "A")
    await host.seed("a child row", for: "B")
    let store = await makeStore(host)
    await store.open(sessionID: "A")
    await store.open(sessionID: "B")
    sendDelta(store, sessionID: "A", seq: 2, kind: ProtocolV1.DeltaKind.userMessage, text: "said while the child was open")
    await store.open(sessionID: "A")
    #expect(await host.snapshots(for: "A").count == 1)
    #expect(await host.all().filter { $0.method == ProtocolV1.Method.sessionSnapshot }.count == 2)
    #expect(await host.snapshots(for: "A").allSatisfy { $0.sinceSeq == nil })
    #expect(store.transcript.count == 2)
  }
  @Test("one residency: a third session pushes the oldest page out") func residencyHoldsOneSession() async {
    let host = Host()
    await host.seed("the line the parent ended on", for: "A")
    await host.seed("a child row", for: "B")
    await host.seed("a third row", for: "C")
    let store = await makeStore(host)
    await store.open(sessionID: "A")
    await store.open(sessionID: "B")
    await store.open(sessionID: "C")
    await host.seed("written while nobody was looking", for: "A")
    await store.open(sessionID: "A")
    #expect(await host.snapshots(for: "A").count == 2)
    #expect(await host.snapshots(for: "A").last?.sinceSeq == nil)
    #expect(texts(store).contains("written while nobody was looking"))
    #expect(texts(store).contains("the line the parent ended on"))
  }
  @Test("a reconnect is not a continuation: the resident is dropped and the page asked again") func reconnectInvalidatesResidency() async {
    let host = Host()
    await host.seed("the line the parent ended on", for: "A")
    await host.seed("a child row", for: "B")
    let store = await makeStore(host)
    await store.open(sessionID: "A")
    await store.open(sessionID: "B")
    sendDelta(store, sessionID: "A", seq: 2, kind: ProtocolV1.DeltaKind.userMessage, text: "said while the child was open")
    await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "socket was cut"))
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "A")
    #expect(await host.snapshots(for: "A").count == 2)
    #expect(await host.snapshots(for: "A").last?.sinceSeq == nil)
  }
  @Test("a farewell drops its own residency and leaves another page's alone") func closeSessionOwnsItsResidency() async {
    let host = Host()
    await host.seed("the line the parent ended on", for: "A")
    await host.seed("a child row", for: "B")
    let store = await makeStore(host)
    await store.open(sessionID: "A")
    await store.open(sessionID: "B")
    store.closeSession(sessionID: "A")
    await store.open(sessionID: "A")
    #expect(await host.snapshots(for: "A").count == 2)
    let second = Host()
    await second.seed("the line the parent ended on", for: "A")
    await second.seed("a child row", for: "B")
    let other = await makeStore(second)
    await other.open(sessionID: "A")
    await other.open(sessionID: "B")
    sendDelta(other, sessionID: "A", seq: 2, kind: ProtocolV1.DeltaKind.userMessage, text: "said while the child was open")
    other.closeSession(sessionID: "B")
    await other.open(sessionID: "A")
    #expect(await second.snapshots(for: "A").count == 1)
    #expect(texts(other).contains("said while the child was open"))
  }
}
