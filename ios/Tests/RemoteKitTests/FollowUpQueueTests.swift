import Foundation
import Testing
@testable import RemoteKit
private actor PromptRecorder: SessionPromptTransport {
  private var sent: [JSONValue] = []
  private let refusing: Set<String>
  init(refusing: Set<String> = []) { self.refusing = refusing }
  func sendPrompt(_ payload: JSONValue) async throws -> JSONValue {
    let text = payload["text"]?.stringValue ?? ""
    sent.append(payload)
    guard !refusing.contains(text) else { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.invalidArgs, message: "the host will not take this line")) }
    return .object(["accepted": .bool(true)])
  }
  var count: Int { sent.count }
  var texts: [String] { sent.compactMap { $0["text"]?.stringValue } }
  var requestIDs: [String] { sent.compactMap { $0["requestId"]?.stringValue } }
}
private func turnEnd(_ sessionID: String) -> JSONValue { .object(["sessionId": .string(sessionID), "kind": .string(ProtocolV1.DeltaKind.turnEnd), "reason": .string("end_turn")]) }
private func echo(_ sessionID: String, text: String, messageID: String) -> JSONValue { .object(["sessionId": .string(sessionID), "kind": .string(ProtocolV1.DeltaKind.userMessage), "messageId": .string(messageID), "text": .string(text)]) }
private func toolCall(_ sessionID: String, callID: String) -> JSONValue {
  .object(["sessionId": .string(sessionID), "kind": .string(ProtocolV1.DeltaKind.toolCall), "callId": .string(callID), "name": .string("read_file"), "argumentsDelta": .string("{}")])
}
@Suite("prompt queued behind the running turn") @MainActor struct FollowUpQueueTests {
  private func makeStore(prompt: PromptRecorder) -> SessionStore { makeTestStore(readTransport: EmptyBaseline(), promptTransport: prompt, topicThreadDefaults: scratchDefaults("follow-up")) }
  private func runningTurn(_ prompt: PromptRecorder) async -> SessionStore {
    let store = makeStore(prompt: prompt)
    await store.open(sessionID: "s1")
    await store.adoptLink(.live(paired: true))
    #expect(await store.send("first") == true)
    store.apply(seq: 1, topic: ProtocolV1.Topic.sessionDelta, payload: toolCall("s1", callID: "c1"))
    return store
  }
  @Test("a prompt written mid-turn goes out at once and waits behind the turn") func followUpGoesOutAndWaits() async {
    let spy = PromptRecorder()
    let store = await runningTurn(spy)
    #expect(store.turnRunning)
    #expect(store.transcript.map(\.kind) == [.user, .toolCall])
    #expect(await store.send("second") == true)
    #expect(await spy.texts == ["first", "second"])
    let ids = await spy.requestIDs
    #expect(Set(ids).count == 2)
    #expect(store.turnRunning)
    #expect(store.transcript.map(\.kind) == [.user, .toolCall])
    #expect(store.queuedBehindTurn.map(\.text) == ["second"])
    store.apply(seq: 2, topic: ProtocolV1.Topic.sessionDelta, payload: toolCall("s1", callID: "c2"))
    #expect(store.transcript.map(\.kind) == [.user, .toolCall, .toolCall])
    #expect(store.transcript.contains { $0.text == "second" } == false)
  }
  @Test("the turn end lands the waiting prompts in send order and the next turn keeps Stop") func turnEndLandsThemInOrder() async {
    let spy = PromptRecorder()
    let store = await runningTurn(spy)
    #expect(await store.send("second") == true)
    #expect(await store.send("third") == true)
    #expect(await spy.texts == ["first", "second", "third"])
    #expect(store.queuedBehindTurn.map(\.text) == ["second", "third"])
    store.apply(seq: 2, topic: ProtocolV1.Topic.sessionDelta, payload: turnEnd("s1"))
    #expect(store.transcript.suffix(2).map(\.text) == ["second", "third"])
    #expect(store.queuedBehindTurn.isEmpty)
    #expect(store.turnRunning)
    store.apply(seq: 3, topic: ProtocolV1.Topic.sessionDelta, payload: turnEnd("s1"))
    #expect(store.turnRunning == false)
    #expect(store.transcript.suffix(2).map(\.text) == ["second", "third"])
  }
  @Test("the host's echo of a mid-turn prompt lands in the running turn without a second row") func echoOfAWaitingPromptDoesNotDuplicate() async {
    let spy = PromptRecorder()
    let store = await runningTurn(spy)
    #expect(await store.send("second") == true)
    let rows = store.transcript.count
    store.apply(seq: 2, topic: ProtocolV1.Topic.sessionDelta, payload: echo("s1", text: "second", messageID: "m1"))
    #expect(store.transcript.count == rows + 1)
    #expect(store.transcript.last?.text == "second")
    #expect(store.queuedBehindTurn.isEmpty)
    store.apply(seq: 3, topic: ProtocolV1.Topic.sessionDelta, payload: toolCall("s1", callID: "c2"))
    #expect(store.transcript.suffix(2).map(\.kind) == [.user, .toolCall])
    store.apply(seq: 4, topic: ProtocolV1.Topic.sessionDelta, payload: turnEnd("s1"))
    #expect(store.turnRunning == false)
    #expect(store.transcript.filter { $0.text == "second" }.count == 1)
  }
  @Test("a refused follow-up leaves the turn it was queued behind running") func refusedFollowUpKeepsTheTurn() async {
    let spy = PromptRecorder(refusing: ["second"])
    let store = await runningTurn(spy)
    #expect(await store.send("second") == false)
    #expect(store.turnRunning)
    #expect(store.queuedBehindTurn.isEmpty)
    #expect(store.transcript.contains { $0.text == "second" } == false)
    #expect(store.composerError?.contains(ProtocolV1.Code.invalidArgs) == true)
    #expect(store.errorMessage?.contains(ProtocolV1.Code.invalidArgs) == true)
  }
  @Test("a prompt sent with no turn running lands at once, as it did before") func ordinarySendLandsAtOnce() async {
    let spy = PromptRecorder()
    let store = makeStore(prompt: spy)
    await store.open(sessionID: "s1")
    await store.adoptLink(.live(paired: true))
    #expect(await store.send("hello") == true)
    #expect(await spy.texts == ["hello"])
    #expect(store.transcript.map(\.text) == ["hello"])
    #expect(store.queuedBehindTurn.isEmpty)
    #expect(store.turnRunning)
  }
  @Test("a session being left takes its waiting prompts with it") func sessionSwitchDropsWaitingRows() async {
    let spy = PromptRecorder()
    let store = await runningTurn(spy)
    #expect(await store.send("second") == true)
    await store.open(sessionID: "s2")
    #expect(store.queuedBehindTurn.isEmpty)
  }
}
