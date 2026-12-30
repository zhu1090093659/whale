import Foundation
import Testing
@testable import RemoteKit
@Suite("turn cursor") struct TurnCursorTests {
  private func liveTurn(rows: Int = 19) -> [TranscriptItem] {
    var items = (0..<20).map { index in
      TranscriptItem(kind: index == 0 ? .user : .assistant, text: "baseline \(index)", turn: 1)
    }
    var cursor = TurnCursor()
    cursor.rebase(maxTurn: 1)
    let kinds: [TranscriptItem.Kind] = [.reasoning, .assistant, .toolCall]
    for index in 0..<rows {
      cursor.liveActivity()
      items.appendStreaming(kind: kinds[index % kinds.count], text: "delta \(index)", turn: cursor.current)
    }
    return items
  }
  @Test("a live turn stays one turn however many rows stream into it") func oneLiveTurn() {
    let items = liveTurn()
    #expect(items.count == 39)
    #expect(items.allSatisfy { $0.turn == 1 })
    #expect(TurnAnchors.anchors(of: items).count == 1)
  }
  @Test("a prompt after the turn ended opens the next turn") func promptOpensNextTurn() {
    var cursor = TurnCursor()
    cursor.rebase(maxTurn: 1)
    cursor.turnEnded()
    #expect(cursor.liveUserMessage() == 2)
    #expect(cursor.current == 2)
    #expect(cursor.insideTurn)
  }
  @Test("a notification inside the turn does not open one") func notificationStaysInTurn() {
    var cursor = TurnCursor()
    cursor.rebase(maxTurn: 1)
    cursor.liveActivity()
    #expect(cursor.liveUserMessage() == 1)
    #expect(cursor.current == 1)
  }
  @Test("the host's usage turn re-anchors the rows that follow it") func foldUsageTurn() {
    var cursor = TurnCursor()
    cursor.rebase(maxTurn: 1)
    cursor.fold(usageTurn: nil)
    #expect(cursor.current == 1)
    cursor.fold(usageTurn: 7)
    #expect(cursor.current == 7)
    var items: [TranscriptItem] = []
    cursor.liveActivity()
    items.appendStreaming(kind: .assistant, text: "one", turn: cursor.current)
    items.appendStreaming(kind: .reasoning, text: "two", turn: cursor.current)
    #expect(items.map(\.turn) == [7, 7])
  }
  @Test("a prompt this phone sends opens a turn by its own count") func sentPromptOpensTurn() {
    var cursor = TurnCursor()
    #expect(cursor.openedTurn() == 0)
    #expect(cursor.openedTurn() == 1)
    #expect(cursor.insideTurn)
  }
  @Test("a rebase with no number to adopt keeps the count it has") func rebaseWithoutNumber() {
    var cursor = TurnCursor()
    cursor.fold(usageTurn: 3)
    cursor.rebase(maxTurn: nil)
    #expect(cursor.current == 3)
    #expect(cursor.insideTurn == false)
  }
  @Test("an increment does not overwrite the turn a row already states") func mergeKeepsExistingTurn() {
    var rows: [TranscriptItem] = []
    rows.appendStreaming(kind: .assistant, text: "a", turn: 4)
    rows.appendStreaming(kind: .assistant, text: "b", turn: 9)
    #expect(rows.count == 1)
    #expect(rows[0].text == "ab")
    #expect(rows[0].turn == 4)
    rows.appendStreaming(kind: .reasoning, text: "c", turn: nil)
    rows.appendStreaming(kind: .reasoning, text: "d", turn: 5)
    #expect(rows[1].text == "cd")
    #expect(rows[1].turn == 5)
  }
  @Test("a tool result lands in the turn its call was opened in") func toolResultCarriesTurn() {
    var rows: [TranscriptItem] = []
    rows.applyToolCallDelta(callID: "call_1", name: "read", argumentsDelta: "{}", turn: 6)
    rows.applyToolResultDelta(callID: "call_1", output: "body", isError: false, meta: nil, turn: 6)
    rows.applyToolResultDelta(callID: "call_2", output: "body", isError: false, meta: nil, turn: 6)
    #expect(rows.map(\.turn) == [6, 6])
  }
  private func baseline(turn: Int = 1, replies: Int = 19) -> JSONValue {
    var entries: [JSONValue] = [.object(["seq": .int(1), "time": .double(1_760_000_000_000), "type": .string("user/message"), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string("the prompt")])])])])]
    for index in 1...replies {
      entries.append(.object(["seq": .int(index + 1), "time": .double(1_760_000_000_000 + Double(index)), "type": .string("assistant/message"), "data": .object(["turn": .int(turn), "message": .object(["content": .array([.object(["type": .string("text"), "text": .string("reply \(index)")])])])])]))
    }
    return .object(["turns": .array([.object(["entries": .array(entries)])]), "lastSeq": .int(replies + 1)])
  }
  private func delta(_ kind: String, _ fields: [String: JSONValue] = [:]) -> JSONValue {
    var payload: [String: JSONValue] = ["sessionId": .string("s1"), "kind": .string(kind)]
    for (key, value) in fields { payload[key] = value }
    return .object(payload)
  }
  private func liveDeltas() -> [JSONValue] {
    var payloads: [JSONValue] = []
    for index in 1...4 {
      payloads.append(delta("reasoning", ["text": .string("thinking \(index)")]))
      payloads.append(delta("text", ["text": .string("answer \(index)")]))
      payloads.append(delta("tool-call", ["callId": .string("call_\(index)"), "name": .string("read"), "argumentsDelta": .string(#"{"path":"a\(index).txt"}"#)]))
      payloads.append(delta("tool-result", ["callId": .string("unseen_\(index)"), "output": .string("body \(index)"), "isError": .bool(false)]))
    }
    payloads.append(delta("reasoning", ["text": .string("one last thought")]))
    payloads.append(delta("text", ["text": .string("one last answer")]))
    payloads.append(delta("user-message", ["messageId": .string("m-notice"), "text": .string("background job finished")]))
    return payloads
  }
  @MainActor
  private func openStore() async -> SessionStore {
    let log = EventLog()
    let store = SessionStore(client: BridgeClient(configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!), log: log), log: log, secrets: SecretStore(service: "dev.dsh.Whale.tests.turn-cursor"), cache: nil, launchCache: nil, readTransport: TurnBaselineHost(baseline: baseline()))
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    return store
  }
  @Test("the store stamps every live row with the turn it belongs to") @MainActor func storeStampsLiveRows() async {
    let store = await openStore()
    #expect(store.transcript.count == 20)
    #expect(TurnAnchors.anchors(of: store.transcript).count == 1)
    for (index, payload) in liveDeltas().enumerated() { store.apply(seq: 22 + index, topic: ProtocolV1.Topic.sessionDelta, payload: payload) }
    #expect(store.transcript.count == 39)
    #expect(store.transcript[0].turn == nil)
    #expect(store.transcript.dropFirst().allSatisfy { $0.turn == 1 })
    #expect(TurnAnchors.anchors(of: store.transcript).count == 1)
  }
  @Test("turn end retires the owning run before the roster refreshes") @MainActor func turnEndStopsPendingRows() async {
    let store = await openStore()
    store.adoptRoster(["s1", "other"].map { RemoteSession(id: $0, title: $0, updatedAt: 1, agentRunning: true) })
    store.apply(seq: 22, topic: ProtocolV1.Topic.sessionDelta, payload: delta("text", ["text": .string("final")]))
    store.apply(seq: 23, topic: ProtocolV1.Topic.sessionDelta, payload: delta("turn-end", ["reason": .string("completed")]))
    #expect(store.transcript.last?.text == "final")
    #expect(store.transcript.last?.streaming == false)
    #expect(store.sessions.first { $0.id == "s1" }?.agentRunning == false)
    #expect(store.sessions.first { $0.id == "other" }?.agentRunning == true)
  }
  @Test("a prompt after the turn ended is the next turn, not another row of the last one") @MainActor func storeOpensTheNextTurn() async {
    let store = await openStore()
    store.apply(seq: 22, topic: ProtocolV1.Topic.sessionDelta, payload: delta("reasoning", ["text": .string("one more thought")]))
    store.apply(seq: 23, topic: ProtocolV1.Topic.sessionDelta, payload: delta("turn-end", ["reason": .string("completed")]))
    store.apply(seq: 24, topic: ProtocolV1.Topic.sessionDelta, payload: delta("user-message", ["messageId": .string("m-next"), "text": .string("now do the other thing")]))
    #expect(store.transcript.count == 22)
    #expect(store.transcript[20].turn == 1)
    #expect(store.transcript.last?.turn == 2)
    #expect(TurnAnchors.anchors(of: store.transcript).count == 2)
  }
}
private actor TurnBaselineHost: SessionReadTransport {
  private let baseline: JSONValue
  init(baseline: JSONValue) { self.baseline = baseline }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    guard method == ProtocolV1.Method.sessionSnapshot else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: "\(method) is not served by this fixture")) }
    return baseline
  }
}
