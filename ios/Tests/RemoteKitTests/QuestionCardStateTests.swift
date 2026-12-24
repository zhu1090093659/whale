import Foundation
import Testing
@testable import RemoteKit
private struct StubAnswerWire: PendingCardAnswerTransport {
  enum Outcome: Sendable {
    case accepted
    case refused(String)
  }
  let outcome: Outcome
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    switch outcome {
    case .accepted: return .object(["ok": .bool(true)])
    case .refused(let code): throw BridgeRequestFailure.refused(BridgeFailure(code: code, message: "\(method): \(code)"))
    }
  }
}
@Suite("A skipped question is one wire shape") struct QuestionSkipAnswerTests {
  @Test("an empty answer is { id, selected: [] } and carries no custom key") func skipIsTheEmptyAnswer() throws {
    let payload = Questions.answerRequest(sessionID: "session-skip", callID: "bridge:automation-1", answers: [QuestionAnswer(id: "q1")])
    let answers = try #require(payload["answers"]?.arrayValue)
    #expect(answers.count == 1)
    let first = try #require(answers.first?.objectValue)
    #expect(Set(first.keys) == ["id", "selected"], "the answer frame is \(first)")
    #expect(first["id"]?.stringValue == "q1")
    #expect(first["selected"]?.arrayValue?.isEmpty == true)
    #expect(first["custom"] == nil, "a skip carried a custom key: \(first)")
    #expect(payload["sessionId"]?.stringValue == "session-skip")
    #expect(payload["callId"]?.stringValue == "bridge:automation-1")
  }
  @Test("a picked answer keeps its custom key, so the two are still distinguishable") func pickedAnswerKeepsCustom() throws {
    let payload = Questions.answerRequest(sessionID: "session-skip", callID: "bridge:automation-1", answers: [QuestionAnswer(id: "q2", selected: ["left"], custom: "because")])
    let first = try #require(payload["answers"]?.arrayValue?.first?.objectValue)
    #expect(first["custom"]?.stringValue == "because")
    #expect(first["selected"]?.arrayValue?.map(\.stringValue) == ["left"])
  }
}
@Suite("A closed question card") @MainActor struct HiddenQuestionStateTests {
  private func makeStore(answers: (any PendingCardAnswerTransport)? = nil) throws -> SessionStore { makeTestStore(cache: try TranscriptCache(inMemory: true), launchCache: nil, answerTransport: answers) }
  private func question(session: String, call: String, state: String = "open", ask: String = "Which way?") -> JSONValue {
    .object(["sessionId": .string(session), "callId": .string(call), "state": .string(state), "questions": .array([.object(["id": .string("\(call)-q1"), "question": .string(ask), "options": .array([.object(["label": .string("left")]),.object(["label": .string("right")])])])])])
  }
  private func deliver(_ store: SessionStore, seq: Int, _ payload: JSONValue) { store.apply(seq: seq, topic: ProtocolV1.Topic.questionRequest, payload: payload) }
  private func request(_ store: SessionStore, key: String) throws -> QuestionRequest {
    try #require(store.questions.first { $0.key == key })
  }
  @Test("closing the same card twice records one key") func closeIsIdempotent() throws {
    let store = try makeStore()
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    let held = try request(store, key: "A/c1")
    #expect(!store.isQuestionHidden(held), "a freshly folded card started closed")
    store.hideQuestion(held)
    #expect(store.isQuestionHidden(held))
    #expect(store.hiddenQuestionKeys == ["A/c1"])
    store.hideQuestion(held)
    #expect(store.hiddenQuestionKeys.count == 1, "a second close stacked \(store.hiddenQuestionKeys)")
    #expect(store.hiddenQuestions(sessionID: "A").map(\.key) == ["A/c1"])
  }
  @Test("closing a card leaves the question itself waiting") func closeKeepsTheQuestion() throws {
    let store = try makeStore()
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    store.hideQuestion(try request(store, key: "A/c1"))
    #expect(store.questions.map(\.key) == ["A/c1"])
    #expect(store.questions.first?.state == "open")
  }
  @Test("hidden cards are listed per session") func hiddenListIsScopedToItsSession() throws {
    let store = try makeStore()
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    deliver(store, seq: 2, question(session: "A", call: "c2"))
    deliver(store, seq: 3, question(session: "B", call: "c3"))
    store.hideQuestion(try request(store, key: "A/c1"))
    store.hideQuestion(try request(store, key: "B/c3"))
    #expect(store.hiddenQuestions(sessionID: "A").map(\.key) == ["A/c1"])
    #expect(store.hiddenQuestions(sessionID: "B").map(\.key) == ["B/c3"])
    #expect(store.hiddenQuestions(sessionID: "C").isEmpty)
    #expect(store.isQuestionHidden(try request(store, key: "A/c2")) == false)
  }
  @Test("a call id that names a card reopens only that card") func reopenNarrowsToOneCard() throws {
    let store = try makeStore()
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    deliver(store, seq: 2, question(session: "A", call: "c2"))
    deliver(store, seq: 3, question(session: "B", call: "c3"))
    for key in ["A/c1", "A/c2", "B/c3"] { store.hideQuestion(try request(store, key: key)) }
    #expect(store.reopenHiddenQuestions(sessionID: "A", callID: "c2") == 1)
    #expect(store.isQuestionHidden(try request(store, key: "A/c2")) == false)
    #expect(store.isQuestionHidden(try request(store, key: "A/c1")))
    #expect(store.isQuestionHidden(try request(store, key: "B/c3")))
    #expect(store.hiddenQuestions(sessionID: "A").map(\.key) == ["A/c1"])
  }
  @Test("a call id that names nothing reopens every closed card of that session") func reopenWithoutAMatchTakesTheWholeSession() throws {
    let store = try makeStore()
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    deliver(store, seq: 2, question(session: "A", call: "c2"))
    deliver(store, seq: 3, question(session: "B", call: "c3"))
    for key in ["A/c1", "A/c2", "B/c3"] { store.hideQuestion(try request(store, key: key)) }
    #expect(store.reopenHiddenQuestions(sessionID: "A", callID: "call_automation_question") == 2)
    #expect(store.hiddenQuestions(sessionID: "A").isEmpty)
    #expect(store.isQuestionHidden(try request(store, key: "A/c1")) == false)
    #expect(store.isQuestionHidden(try request(store, key: "A/c2")) == false)
    #expect(store.hiddenQuestions(sessionID: "B").map(\.key) == ["B/c3"])
  }
  @Test("reopening with no call id reopens the session's cards, and an empty session reopens nothing") func reopenDefaultsToTheWholeSession() throws {
    let store = try makeStore()
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    deliver(store, seq: 2, question(session: "A", call: "c2"))
    for key in ["A/c1", "A/c2"] { store.hideQuestion(try request(store, key: key)) }
    #expect(store.reopenHiddenQuestions(sessionID: "A") == 2)
    #expect(store.hiddenQuestionKeys.isEmpty)
    #expect(store.reopenHiddenQuestions(sessionID: "A") == 0)
    #expect(store.reopenHiddenQuestions(sessionID: "B", callID: "c1") == 0)
  }
  @Test("an accepted answer retires the card and the state that hid it") func acceptedAnswerClearsHiddenState() async throws {
    let store = try makeStore(answers: StubAnswerWire(outcome: .accepted))
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    let held = try request(store, key: "A/c1")
    store.hideQuestion(held)
    #expect(store.isQuestionHidden(held))
    await store.answerQuestion(held, answers: [QuestionAnswer(id: "c1-q1")])
    #expect(store.questions.isEmpty)
    #expect(store.hiddenQuestionKeys.isEmpty, "a retired card left \(store.hiddenQuestionKeys)")
    #expect(store.hiddenQuestions(sessionID: "A").isEmpty)
  }
  @Test("a question-unknown refusal retires the card and the state that hid it") func unknownRefusalClearsHiddenState() async throws {
    let store = try makeStore(answers: StubAnswerWire(outcome: .refused(ProtocolV1.Code.questionUnknown)))
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    let held = try request(store, key: "A/c1")
    store.hideQuestion(held)
    await store.answerQuestion(held, answers: [QuestionAnswer(id: "c1-q1")])
    #expect(store.questions.isEmpty)
    #expect(store.hiddenQuestionKeys.isEmpty, "a refused card left \(store.hiddenQuestionKeys)")
  }
  @Test("a refusal that proves nothing keeps the card closed, not retired") func otherRefusalsKeepTheClosedCard() async throws {
    let store = try makeStore(answers: StubAnswerWire(outcome: .refused(ProtocolV1.Code.invalidArgs)))
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    let held = try request(store, key: "A/c1")
    store.hideQuestion(held)
    await store.answerQuestion(held, answers: [QuestionAnswer(id: "c1-q1")])
    #expect(store.questions.map(\.key) == ["A/c1"])
    #expect(store.isQuestionHidden(held))
  }
  @Test("the host's settled notice retires the card and the state that hid it") func settledNoticeClearsHiddenState() throws {
    let store = try makeStore()
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    let held = try request(store, key: "A/c1")
    store.hideQuestion(held)
    deliver(store, seq: 2, .object(["sessionId": .string("A"), "callId": .string("c1"), "state": .string(QuestionRequest.settledState), "questions": .array([])]))
    #expect(store.questions.isEmpty)
    #expect(store.hiddenQuestionKeys.isEmpty, "a settled card left \(store.hiddenQuestionKeys)")
    #expect(store.reopenHiddenQuestions(sessionID: "A") == 0)
  }
  @Test("unpairing clears the closed keys with the cards") func unpairClearsHiddenState() async throws {
    let store = try makeStore()
    deliver(store, seq: 1, question(session: "A", call: "c1"))
    deliver(store, seq: 2, question(session: "B", call: "c2"))
    store.hideQuestion(try request(store, key: "A/c1"))
    store.hideQuestion(try request(store, key: "B/c2"))
    #expect(store.hiddenQuestionKeys.count == 2)
    await store.unpair()
    #expect(store.questions.isEmpty)
    #expect(store.hiddenQuestionKeys.isEmpty, "unpairing left \(store.hiddenQuestionKeys)")
    #expect(store.hiddenQuestions(sessionID: "A").isEmpty)
  }
}
