import Foundation
import Testing
@testable import RemoteKit
private final class CardClock { var now = Date(timeIntervalSince1970: 1_760_000_000) }
private final class StubQuestionList: QuestionListTransport, @unchecked Sendable {
  let answer: JSONValue
  private(set) var count = 0
  init(_ answer: JSONValue) { self.answer = answer }
  func listPendingQuestions() async throws -> JSONValue {
    count += 1
    return answer
  }
}
private struct RefusingQuestionList: QuestionListTransport {
  let code: String
  func listPendingQuestions() async throws -> JSONValue { throw BridgeRequestFailure.refused(BridgeFailure(code: code, message: code)) }
}
private struct StubAnswers: PendingCardAnswerTransport {
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue { .object(["ok": .bool(true)]) }
}
@Suite("question.list reconciliation") @MainActor struct QuestionReconcileTests {
  private func makeStore(cache: TranscriptCache? = nil, questions: (any QuestionListTransport)? = nil) -> SessionStore { makeTestStore(cache: cache, answerTransport: StubAnswers(), questionListTransport: questions, now: { CardClock().now }) }
  private func armLiveList(_ store: SessionStore) { store.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.questionListCapability]) }
  private let session = "session-aaaa"
  private let call = "bridge:held"
  private var payload: JSONValue {
    .object(["sessionId": .string(session), "callId": .string(call), "state": .string("open"), "questions": .array([.object(["id": .string("q1"), "question": .string("Which way?"), "options": .array([.object(["label": .string("left")]), .object(["label": .string("right")])])])])])
  }
  private var otherPayload: JSONValue { .object(["sessionId": .string("session-bbbb"), "callId": .string("bridge:other"), "state": .string("open"), "questions": .array([.object(["id": .string("q1"), "question": .string("Which one?")])])]) }
  private func row(_ frame: JSONValue) -> JSONValue {
    var object: [String: JSONValue] = ["payload": frame]
    if let request = Questions.parseRequest(frame) {
      object["key"] = .string(request.key)
      object["sessionId"] = .string(request.sessionID)
      object["state"] = .string(request.state)
    }
    return .object(object)
  }
  private func list(_ rows: [JSONValue], complete: Bool = true) -> JSONValue { .object(["questions": .array(rows), "complete": .bool(complete)]) }
  private func holdACard(_ store: SessionStore, cache: TranscriptCache?) async {
    store.apply(seq: 1, topic: ProtocolV1.Topic.questionRequest, payload: payload)
    if let cache {
      await store.flushCardWrites()
      let rows = (try? cache.loadPendingCards())?.questions ?? []
      #expect(rows.count == 1, "the announcement did not reach the disk")
    }
  }
  @Test("An empty complete list retires the card and its row") func emptyListRetiresTheCardAndItsRow() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let store = makeStore(cache: cache, questions: StubQuestionList(list([])))
    await holdACard(store, cache: cache)
    #expect(store.questions.count == 1)
    armLiveList(store)
    let retired = await store.refreshPendingQuestions(reason: "test")
    #expect(retired == ["\(session)/\(call)"], "the read must name what it took away")
    #expect(store.questions.isEmpty, "the host holds nothing, so no card may stand")
    await store.flushCardWrites()
    let left = (try? cache.loadPendingCards())?.questions ?? []
    #expect(left.isEmpty, "the disk row outlived the card it belonged to")
  }
  @Test("A list that names the card leaves it answerable") func aListedCardStaysAnswerable() async throws {
    let store = makeStore(questions: StubQuestionList(list([row(payload)])))
    await holdACard(store, cache: nil)
    let request = try #require(store.questions.first)
    armLiveList(store)
    let retired = await store.refreshPendingQuestions(reason: "test")
    #expect(retired.isEmpty, "the host still holds it; nothing was taken away")
    #expect(store.questions.count == 1, "the host still holds it; the card may not go")
    #expect(store.isQuestionHidden(request) == false, "reconciliation closed a live card")
    await store.answerQuestion(request, answers: [QuestionAnswer(id: "q1", selected: ["left"])])
    #expect(store.questions.isEmpty)
  }
  @Test("A question this phone never heard of is adopted, and its disk row with it") func anUnheardQuestionIsAdopted() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let store = makeStore(cache: cache, questions: StubQuestionList(list([row(payload)])))
    #expect(store.questions.isEmpty, "this phone was told about a card before the read")
    armLiveList(store)
    let retired = await store.refreshPendingQuestions(reason: "test")
    #expect(retired.isEmpty)
    #expect(store.questions.map(\.key) == ["\(session)/\(call)"])
    await store.flushCardWrites()
    let rows = (try? cache.loadPendingCards())?.questions ?? []
    #expect(rows.count == 1, "an adopted card that never reaches the disk answers nothing after a relaunch")
    let adopted = try #require(store.questions.first)
    await store.answerQuestion(adopted, answers: [QuestionAnswer(id: "q1", selected: ["left"])])
    #expect(store.questions.isEmpty)
  }
  @Test("A partial answer adopts the rows it names and retires nothing") func aPartialAnswerAdoptsButNeverRetires() async throws {
    let store = makeStore(questions: StubQuestionList(list([row(otherPayload)], complete: false)))
    await holdACard(store, cache: nil)
    armLiveList(store)
    let retired = await store.refreshPendingQuestions(reason: "test")
    #expect(retired.isEmpty, "a page is not the whole set, so nothing may leave")
    #expect(store.questions.count == 2, "the row the page did name is still a question the host holds")
  }
  @Test("A card the operator closed is not reopened by the list") func aClosedCardStaysClosed() async throws {
    let store = makeStore(questions: StubQuestionList(list([row(payload)])))
    await holdACard(store, cache: nil)
    let request = try #require(store.questions.first)
    store.hideQuestion(request)
    armLiveList(store)
    let retired = await store.refreshPendingQuestions(reason: "test")
    #expect(retired.isEmpty)
    #expect(store.questions.count == 1)
    #expect(store.isQuestionHidden(request), "the read undid a decision made on this screen")
  }
  @Test("A row nobody can read retires nothing") func anUnreadableRowRetiresNothing() async throws {
    let broken: JSONValue = .object(["key": .string("\(session)/bridge:other")])
    let store = makeStore(questions: StubQuestionList(list([broken])))
    await holdACard(store, cache: nil)
    armLiveList(store)
    await store.refreshPendingQuestions(reason: "test")
    #expect(store.questions.count == 1, "an unreadable row must not clear the screen")
  }
  @Test("The request body is empty, so a strict host cannot refuse it for carrying a scope") func theRequestCarriesNoKey() throws {
    #expect(Questions.listRequest == .object([:]))
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.questionList, payload: Questions.listRequest)
    #expect(text.contains(#""m":"question.list""#))
    #expect(text.contains(#""p":{}"#), "the request body grew a key: \(text)")
  }
  @Test("A refused read retires nothing, whatever the refusal says") func aRefusalRetiresNothing() async throws {
    for code in [ProtocolV1.Code.invalidArgs, ProtocolV1.Code.unknownMethod, ProtocolV1.Code.questionListUnavailable] {
      let store = makeStore(questions: RefusingQuestionList(code: code))
      await holdACard(store, cache: nil)
      armLiveList(store)
      let retired = await store.refreshPendingQuestions(reason: "test")
      #expect(retired.isEmpty)
      #expect(store.questions.count == 1, "\(code) took a card away")
    }
  }
  @Test("A host that announces no list capability is asked nothing") func noCapabilityMeansNoFrame() async throws {
    let transport = StubQuestionList(list([]))
    let store = makeStore(questions: transport)
    await holdACard(store, cache: nil)
    store.hostCapabilitiesFixture = [ProtocolV1.questionCapability]
    await store.adoptLink(.live(paired: true))
    for _ in 0..<20 { await Task.yield() }
    #expect(transport.count == 0, "a frame left the phone for a host that never announced it")
    #expect(store.questions.count == 1, "the card left without an answer")
  }
  @Test("A host that announces it is asked once per connection") func oneReadPerConnection() async throws {
    let transport = StubQuestionList(list([]))
    let store = makeStore(questions: transport)
    await holdACard(store, cache: nil)
    store.hostCapabilitiesFixture = [ProtocolV1.questionCapability, ProtocolV1.questionListCapability]
    await store.adoptLink(.live(paired: true))
    for _ in 0..<200 where !store.questions.isEmpty { await Task.yield() }
    #expect(transport.count == 1)
    #expect(store.questions.isEmpty)
  }
  @Test("A landing reads even when this phone holds no card") func aLandingReadsWithNothingHeld() async throws {
    let transport = StubQuestionList(list([row(payload)]))
    let store = makeStore(questions: transport)
    armLiveList(store)
    let retired = await store.refreshPendingQuestions(reason: "link landing")
    #expect(retired.isEmpty)
    #expect(transport.count == 1, "the landing did not ask")
    #expect(store.questions.map(\.key) == ["\(session)/\(call)"], "the card the host holds never appeared")
  }
}
