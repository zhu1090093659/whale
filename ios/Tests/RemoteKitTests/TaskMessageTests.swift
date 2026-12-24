import Foundation
import Testing
@testable import RemoteKit
private func agentEntry(seq: Int, from child: String?, text: String, kind: String = "agent-message", form: String = "relay") -> JSONValue {
  var source: [String: JSONValue] = ["kind": .string(kind), "form": .string(form)]
  if let child { source["senderSessionId"] = .string(child) }
  return .object(["type": .string("user/message"), "seq": .int(seq), "time": .int(1_760_000_000_000 + seq), "data": .object(["content": .array([.object(["type": .string("text"), "text": .string(text)])]), "source": .object(source), "role": .string("user"), "id": .string("m-\(seq)")])])
}
private func sendCall(seq: Int, callID: String, to peer: String, text: String) -> JSONValue {
  let arguments = "{\"agent_id\":\"" + peer + "\",\"message\":\"" + text + "\"}"
  return .object(["type": .string("tool/call"), "seq": .int(seq), "time": .int(1_760_000_000_000 + seq), "data": .object(["turn": .int(1), "callId": .string(callID), "name": .string("send_message"), "arguments": .string(arguments)])])
}
private func sendResult(seq: Int, callID: String) -> JSONValue {
  .object(["type": .string("tool/result"), "seq": .int(seq), "time": .int(1_760_000_000_000 + seq), "data": .object(["turn": .int(1), "message": .object(["role": .string("tool"), "toolCallId": .string(callID), "content": .array([.object(["type": .string("text"), "text": .string(#"{"messageId":"m-sent-1"}"#)])]), "isError": .bool(false)])])])
}
private func ptcDispatch(seq: Int, subCallID: String, name: String, arguments: JSONValue, answered: Bool = false, isError: Bool = false) -> JSONValue {
  var data: [String: JSONValue] = ["rootCallId": .string("call_root"), "parentCallId": .string("call_root"), "subCallId": .string(subCallID), "name": .string(name), "arguments": arguments]
  if answered { data["isError"] = .bool(isError) }
  return .object(["type": .string(answered ? "tool/ptc-dispatch" : "tool/ptc-dispatch-start"), "seq": .int(seq), "time": .int(1_760_000_000_000 + seq), "data": .object(data)])
}
private func baseline(_ entries: [JSONValue]) -> JSONValue { .object(["lastSeq": .int(entries.count), "turns": .array([.object(["entries": .array(entries)])])]) }
@Suite("task messages") struct TaskMessageRowsTests {
  @Test("a child's relay is one row of the body and one line of its thread") func relayIsARowAndAThreadLine() {
    let rendered = SnapshotRenderer.render(ThreadFixture.parentSnapshot())
    let rows = rendered.items.filter { $0.task != nil }
    #expect(rows.count == 2)
    let relay = rows[0]
    #expect(relay.task?.kind == .relay)
    #expect(relay.task?.direction == .inbound)
    #expect(relay.task?.peerSessionID == ThreadFixture.childID)
    #expect(relay.task?.form == "relay")
    #expect(relay.task?.sourceKind == "agent-message")
    #expect(relay.task?.count == 1)
    #expect(relay.text.contains("probe result: probe-pkrwopta"))
    #expect(relay.seq == 472)
    #expect(relay.time == 1792278837703)
    #expect(relay.author == .agent)
    let thread = rendered.threads.thread(childID: ThreadFixture.childID)
    #expect(thread?.replies.count == 2)
    #expect(thread?.replies.first?.text == relay.text)
  }
  @Test("the same entry delivered twice is one row, and one thread line") func replayedEntryIsOneRow() {
    let entry = agentEntry(seq: 90, from: "child-a", text: "only once")
    let rendered = SnapshotRenderer.render(baseline([entry, entry]))
    #expect(rendered.items.count == 1)
    #expect(rendered.items[0].task?.count == 1)
    #expect(rendered.items[0].task?.seqs == [90])
    #expect(rendered.threads.thread(childID: "child-a")?.replies.count == 1)
  }
  @Test("consecutive relays from one child are one row that says how many") func consecutiveRelaysMerge() {
    let rendered = SnapshotRenderer.render(baseline([agentEntry(seq: 100, from: "child-a", text: "first"), agentEntry(seq: 101, from: "child-a", text: "second"), agentEntry(seq: 102, from: "child-a", text: "third")]))
    #expect(rendered.items.count == 1)
    let row = rendered.items[0]
    #expect(row.task?.count == 3)
    #expect(row.task?.isMerged == true)
    #expect(row.task?.seqs == [100, 101, 102])
    #expect(row.text == "first" + "\n\n" + "second" + "\n\n" + "third")
    #expect(row.seq == 102)
    #expect(row.time == 1_760_000_000_102)
    #expect(rendered.threads.thread(childID: "child-a")?.replies.count == 3)
  }
  @Test("a relay from another child starts a row of its own") func anotherChildBreaksTheRun() {
    let rendered = SnapshotRenderer.render(baseline([agentEntry(seq: 110, from: "child-a", text: "a-one"), agentEntry(seq: 111, from: "child-b", text: "b-one"), agentEntry(seq: 112, from: "child-a", text: "a-two")]))
    #expect(rendered.items.map { $0.task?.count } == [1, 1, 1])
    #expect(rendered.items.map { $0.task?.peerSessionID } == ["child-a", "child-b", "child-a"])
  }
  @Test("relays from an unnamed session never fold together") func unnamedPeersDoNotMerge() {
    let rendered = SnapshotRenderer.render(baseline([agentEntry(seq: 120, from: nil, text: "from somewhere"), agentEntry(seq: 121, from: nil, text: "from somewhere else")]))
    #expect(rendered.items.count == 2)
    #expect(rendered.items.allSatisfy { $0.task?.peerSessionID == nil })
    #expect(rendered.items.map { $0.text } == ["from somewhere", "from somewhere else"])
    #expect(rendered.threads.isEmpty)
  }
  @Test("a notice stands alone, and nothing folds into it") func noticeNeverMerges() {
    let rendered = SnapshotRenderer.render(baseline([agentEntry(seq: 130, from: "child-a", text: "still working"), agentEntry(seq: 131, from: "child-a", text: "background subagent finished", kind: "subagent-settled", form: "notice"), agentEntry(seq: 132, from: "child-a", text: "sent again after the notice")]))
    #expect(rendered.items.map { $0.task?.kind } == [.relay, .notice, .relay])
    #expect(rendered.items.map { $0.task?.count } == [1, 1, 1])
    #expect(rendered.items[1].task?.form == "notice")
    #expect(rendered.items[1].task?.isNotice == true)
    #expect(rendered.items[1].text == "background subagent finished")
  }
  @Test("a send_message call is a task row, not a tool card") func outboundCallIsATaskRow() {
    let callID = "call_send_1"
    let rendered = SnapshotRenderer.render(baseline([sendCall(seq: 140, callID: callID, to: "session-child", text: "go and check the logs"), sendResult(seq: 142, callID: callID)]))
    #expect(rendered.items.count == 1)
    #expect(rendered.unknownTypes.isEmpty)
    let row = rendered.items[0]
    #expect(row.task?.kind == .sent)
    #expect(row.task?.direction == .outbound)
    #expect(row.task?.peerSessionID == "session-child")
    #expect(row.task?.callID == callID)
    #expect(row.text == "go and check the logs")
    #expect(row.card == nil)
    #expect(row.toolName == "send_message")
    #expect(row.author == .agent)
  }
  @Test("a PTC dispatch of one send_message is one row, and other sub-calls stay unrendered") func ptcDispatchIsOneRow() {
    let rendered = SnapshotRenderer.render(baseline([
      ptcDispatch(seq: 150, subCallID: "call_root:ptc:1", name: "send_message", arguments: .object(["agent_id": .string("session-child"), "message": .string("status?")])),
      ptcDispatch(seq: 151, subCallID: "call_root:ptc:2", name: "bash", arguments: .object(["command": .string("ls")])),
      ptcDispatch(seq: 152, subCallID: "call_root:ptc:1", name: "send_message", arguments: .object(["agent_id": .string("session-child"), "message": .string("status?")]), answered: true, isError: true),
    ]))
    #expect(rendered.items.count == 1)
    let row = rendered.items[0]
    #expect(row.task?.direction == .outbound)
    #expect(row.task?.peerSessionID == "session-child")
    #expect(row.task?.callID == "call_root:ptc:1")
    #expect(row.text == "status?")
    #expect(row.card == nil)
    #expect(row.isError == true)
    #expect(rendered.unknownTypes == ["tool/ptc-dispatch-start"])
  }
}
@Suite("task message rows") struct TaskMessageListTests {
  private func relay(_ peer: String?, sourceKind: String = "agent-message") -> TaskMessage { TaskMessage(kind: .relay, peerSessionID: peer, sourceKind: sourceKind) }
  @Test("a line folded into a row still recognises a replay of its first half") func replayOfAMergedLineIsNotASecondRow() {
    var rows: [TranscriptItem] = []
    let first = rows.appendTaskMessage(relay("child-a"), text: "one", seq: 10)
    let second = rows.appendTaskMessage(relay("child-a"), text: "two", seq: 11)
    #expect(first && second)
    #expect(rows.count == 1)
    #expect(rows[0].task?.count == 2)
    let replayed = rows.appendTaskMessage(relay("child-a"), text: "one", seq: 10)
    #expect(replayed == false)
    #expect(rows.count == 1)
    #expect(rows[0].task?.count == 2)
  }
  @Test("a live send_message delta opens one row, with the words and no card") func liveOutboundIsOneRow() {
    var rows: [TranscriptItem] = []
    rows.applyToolCallDelta(
      callID: "call_1", name: "send_message",
      argumentsDelta: #"{"agent_id":"session-child","mess"#)
    #expect(rows.count == 1)
    #expect(rows[0].card == nil)
    #expect(rows[0].task == nil)
    rows.applyToolCallDelta(
      callID: "call_1", name: "send_message",
      argumentsDelta: #"age":"one more thing"}"#)
    #expect(rows.count == 1)
    #expect(rows[0].task?.direction == .outbound)
    #expect(rows[0].task?.peerSessionID == "session-child")
    #expect(rows[0].task?.callID == "call_1")
    #expect(rows[0].text == "one more thing")
    rows.applyToolResultDelta(callID: "call_1", output: #"{"messageId":"m-sent-1"}"#, isError: false, meta: nil)
    #expect(rows.count == 1)
    #expect(rows[0].card == nil)
    #expect(rows[0].task?.kind == .sent)
  }
}
@MainActor
@Suite("live task messages") struct LiveTaskMessageTests {
  private static let sessionID = "s-task"
  private static let childID = "child-live-1"
  @Test("a live relay becomes a row and still opens its thread") func liveRelayIsBoth() async {
    let store = await openStore()
    let relay = userMessage(payload: ["messageId": .string("m-live-1"), "text": .string("the logs say the socket was cut"), "actor": .object(["kind": .string("agent"), "sourceKind": .string("agent-message"), "sessionId": .string(Self.childID)])])
    store.apply(seq: 11, topic: ProtocolV1.Topic.sessionDelta, payload: relay)
    #expect(store.transcript.count == 1)
    let row = store.transcript[0]
    #expect(row.task?.kind == .relay)
    #expect(row.task?.direction == .inbound)
    #expect(row.task?.peerSessionID == Self.childID)
    #expect(row.text == "the logs say the socket was cut")
    #expect(row.task?.form == nil)
    #expect(store.threads.thread(childID: Self.childID)?.replies.count == 1)
    store.apply(seq: 11, topic: ProtocolV1.Topic.sessionDelta, payload: relay)
    #expect(store.transcript.count == 1)
    #expect(store.threads.thread(childID: Self.childID)?.replies.count == 1)
  }
  @Test("a live notice without a session still becomes a row") func liveUnattributedNoticeStillLands() async {
    let store = await openStore()
    store.apply(seq: 20, topic: ProtocolV1.Topic.sessionDelta, payload: userMessage(payload: ["messageId": .string("m-live-2"), "text": .string("background subagent finished"), "actor": .object(["kind": .string("agent"), "sourceKind": .string("subagent-settled")])]))
    #expect(store.transcript.count == 1)
    #expect(store.transcript[0].task?.kind == .notice)
    #expect(store.transcript[0].task?.peerSessionID == nil)
    #expect(store.threads.isEmpty)
  }
  private func userMessage(payload: [String: JSONValue]) -> JSONValue {
    var body = payload
    body["sessionId"] = .string(Self.sessionID)
    body["kind"] = .string("user-message")
    return .object(body)
  }
  private func openStore() async -> SessionStore {
    let log = EventLog()
    let store = SessionStore(
      client: BridgeClient(configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!), log: log),
      log: log,
      secrets: SecretStore(service: "dev.dsh.Whale.tests.task-messages"),
      cache: nil,
      launchCache: nil,
      readTransport: TaskBaselineHost(),
      topicThreadDefaults: UserDefaults(suiteName: "dev.dsh.Whale.tests.task-messages")!
    )
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: Self.sessionID)
    return store
  }
}
private actor TaskBaselineHost: SessionReadTransport {
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    guard method == ProtocolV1.Method.sessionSnapshot else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: "\(method) is not served by this fixture")) }
    return .object(["lastSeq": .int(0), "turns": .array([])])
  }
}
@Suite("task messages across an increment") struct TaskMessageMergeTests {
  private func relay(_ peer: String) -> TaskMessage { TaskMessage(kind: .relay, peerSessionID: peer, sourceKind: "agent-message") }
  @Test("an increment does not print a line the row on screen already folded in") func incrementDoesNotRepeatAFoldedLine() {
    var onScreen: [TranscriptItem] = []
    let first = onScreen.appendTaskMessage(relay("child-a"), text: "one", seq: 10)
    let second = onScreen.appendTaskMessage(relay("child-a"), text: "two", seq: 11)
    #expect(first && second)
    #expect(onScreen.count == 1)
    var increment: [TranscriptItem] = []
    let placed = increment.appendTaskMessage(relay("child-a"), text: "two", seq: 11)
    #expect(placed)
    let merged = SnapshotMerge.merged(prefix: onScreen, appending: SnapshotRenderer.Result(items: increment, lastSeq: 12, unknownTypes: []))
    #expect(merged.count == 1)
    #expect(merged[0].task?.count == 2)
    #expect(merged[0].text == "one\n\ntwo")
  }
  @Test("the receipt of a sent message folds in and still builds no card") func receiptFoldsIntoTheSameRow() {
    var onScreen: [TranscriptItem] = []
    let placed = onScreen.appendTaskMessage(TaskMessage(kind: .sent, peerSessionID: "session-child", sourceKind: "tool", toolName: "send_message", callID: "call_1"), text: "go and check", seq: 20)
    #expect(placed)
    let merged = SnapshotMerge.merged(prefix: onScreen, appending: SnapshotRenderer.Result(items: [], lastSeq: 21, unknownTypes: [], foldedResults: [SnapshotRenderer.FoldedResult(callID: "call_1", text: #"{"messageId":"m-1"}"#, isError: false, meta: nil)]))
    #expect(merged.count == 1)
    #expect(merged[0].card == nil)
    #expect(merged[0].text == "go and check")
  }
}
