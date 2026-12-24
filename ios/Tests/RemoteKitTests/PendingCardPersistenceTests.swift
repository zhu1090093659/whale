import Foundation
import Testing
@testable import RemoteKit
private final class CardClock {
  var now = Date(timeIntervalSince1970: 1_760_000_000)
  func advance(_ seconds: TimeInterval) { now = now.addingTimeInterval(seconds) }
}
private struct StubAnswers: PendingCardAnswerTransport {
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
@Suite("Pending cards survive a relaunch") @MainActor struct PendingCardPersistenceTests {
  private func makeStore(cache: TranscriptCache?, clock: CardClock, answers: (any PendingCardAnswerTransport)? = nil) -> SessionStore { makeTestStore(cache: cache, answerTransport: answers, now: { clock.now }) }
  @Test("a question and an unexpired approval come back in a new store") func cardsComeBackWithANewStore() async throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent("dsh-pending-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let path = directory.appendingPathComponent("cache.sqlite")
    let clock = CardClock()
    let first = try TranscriptCache(path: path)
    let store = makeStore(cache: first, clock: clock)
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    await store.flushCardWrites()
    let second = try TranscriptCache(path: path)
    let relaunched = makeStore(cache: second, clock: clock)
    #expect(relaunched.questions.isEmpty)
    #expect(relaunched.heldApprovalIDs.isEmpty)
    await relaunched.restorePendingCards()
    #expect(relaunched.questions.map(\.key) == ["A/c1"])
    #expect(relaunched.questions.first?.questions.first?.question == "Which way?")
    #expect(relaunched.heldApprovalIDs == ["ap1"])
  }
  @Test("a question outlives the approval window it never had") func questionHasNoWindowOfItsOwn() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let clock = CardClock()
    let store = makeStore(cache: cache, clock: clock)
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    await store.flushCardWrites()
    clock.advance(SessionStore.approvalTimeout * 60)
    let relaunched = makeStore(cache: cache, clock: clock)
    await relaunched.restorePendingCards()
    #expect(relaunched.questions.map(\.key) == ["A/c1"])
  }
  @Test("an approval past its window is not restored and leaves the database") func expiredApprovalIsDroppedAndDeleted() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let clock = CardClock()
    let store = makeStore(cache: cache, clock: clock)
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    deliver(store, seq: 2, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    await store.flushCardWrites()
    #expect(try cache.loadPendingCards().approvals.map(\.id) == ["ap1"])
    clock.advance(SessionStore.approvalTimeout + 1)
    let relaunched = makeStore(cache: cache, clock: clock)
    await relaunched.restorePendingCards()
    #expect(relaunched.heldApprovalIDs.isEmpty)
    #expect(try cache.loadPendingCards().approvals.isEmpty)
    #expect(relaunched.questions.map(\.key) == ["A/c1"])
  }
  @Test("a rebuilt connection does not drop the restored cards") func reconnectingKeepsTheRestoredCards() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let clock = CardClock()
    let store = makeStore(cache: cache, clock: clock)
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    await store.flushCardWrites()
    let relaunched = makeStore(cache: cache, clock: clock)
    await relaunched.restorePendingCards()
    await relaunched.adoptLink(.live(paired: true))
    #expect(relaunched.questions.map(\.key) == ["A/c1"])
    #expect(relaunched.heldApprovalIDs == ["ap1"])
  }
  @Test("a replay of one key updates the card in place and keeps its arrival time") func replayUpdatesInPlace() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let clock = CardClock()
    let store = makeStore(cache: cache, clock: clock)
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    await store.flushCardWrites()
    clock.advance(100)
    let relaunched = makeStore(cache: cache, clock: clock)
    await relaunched.restorePendingCards()
    await relaunched.adoptLink(.live(paired: true))
    deliver(relaunched, seq: 3, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A", summary: "run them twice"))
    deliver(relaunched, seq: 4, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1", state: "continued", ask: "Still which way?"))
    #expect(relaunched.heldApprovalIDs == ["ap1"])
    #expect(relaunched.questions.count == 1)
    #expect(relaunched.questions.first?.state == QuestionRequest.State.continued.rawValue)
    await relaunched.flushCardWrites()
    let rows = try cache.loadPendingCards()
    #expect(rows.approvals.count == 1)
    #expect(rows.approvals.first?.summary == "run them twice")
    #expect(rows.questions.count == 1)
    clock.advance(21)
    deliver(relaunched, seq: 5, ProtocolV1.Topic.approvalRequest, approval(id: "ap2", session: "B"))
    #expect(relaunched.heldApprovalIDs == ["ap2"])
  }
  @Test("a settled frame deletes the row it retired") func settledDeletesTheRow() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let store = makeStore(cache: cache, clock: CardClock())
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    await store.flushCardWrites()
    #expect(try cache.loadPendingCards().questions.count == 1)
    deliver(store, seq: 2, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1", state: QuestionRequest.settledState))
    await store.flushCardWrites()
    #expect(store.questions.isEmpty)
    #expect(try cache.loadPendingCards().questions.isEmpty)
  }
  @Test("an accepted answer deletes the row") func acceptedAnswerDeletesTheRow() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let store = makeStore(cache: cache, clock: CardClock(), answers: StubAnswers(outcome: .accepted))
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    await store.flushCardWrites()
    let card = try #require(store.questions.first)
    await store.answerQuestion(card, answers: [QuestionAnswer(id: "c1-q1", selected: ["left"])])
    await store.flushCardWrites()
    #expect(store.questions.isEmpty)
    #expect(store.errorMessage == nil)
    #expect(try cache.loadPendingCards().questions.isEmpty)
  }
  @Test("question-unknown deletes the row of a card an earlier process left") func unknownQuestionDeletesTheRestoredRow() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let clock = CardClock()
    let store = makeStore(cache: cache, clock: clock)
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    await store.flushCardWrites()
    let relaunched = makeStore(cache: cache, clock: clock, answers: StubAnswers(outcome: .refused(ProtocolV1.Code.questionUnknown)))
    await relaunched.restorePendingCards()
    let card = try #require(relaunched.questions.first)
    await relaunched.answerQuestion(card, answers: [QuestionAnswer(id: "c1-q1", selected: ["left"])])
    await relaunched.flushCardWrites()
    #expect(relaunched.questions.isEmpty)
    #expect(relaunched.errorMessage?.hasPrefix("question.answer: \(ProtocolV1.Code.questionUnknown)") == true)
    #expect(try cache.loadPendingCards().questions.isEmpty)
  }
  @Test("an approval decision and approval-unknown both delete the row") func approvalRowsFollowTheirCards() async throws {
    for outcome in [StubAnswers.Outcome.accepted, .refused(ProtocolV1.Code.approvalUnknown)] {
      let cache = try TranscriptCache(inMemory: true)
      let clock = CardClock()
      let store = makeStore(cache: cache, clock: clock)
      deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
      await store.flushCardWrites()
      let relaunched = makeStore(cache: cache, clock: clock, answers: StubAnswers(outcome: outcome))
      await relaunched.restorePendingCards()
      await relaunched.open(sessionID: "A")
      #expect(relaunched.approval?.id == "ap1")
      await relaunched.resolveApproval("allowed-once")
      await relaunched.flushCardWrites()
      #expect(relaunched.heldApprovalIDs.isEmpty)
      #expect(try cache.loadPendingCards().approvals.isEmpty)
    }
  }
  @Test("unpairing clears both the ledger and the database") func unpairClearsBothCopies() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let store = makeStore(cache: cache, clock: CardClock())
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    await store.flushCardWrites()
    await store.unpair()
    #expect(store.questions.isEmpty)
    #expect(store.heldApprovalIDs.isEmpty)
    #expect(try cache.loadPendingCards() == CachedPendingCards())
  }
  @Test("a database that cannot be opened costs the copy on disk and nothing else") func unopenableDatabaseLeavesTheSessionAlone() async throws {
    let store = makeStore(cache: nil, clock: CardClock())
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    await store.restorePendingCards()
    await store.flushCardWrites()
    await store.open(sessionID: "A")
    #expect(store.selectedSessionID == "A")
    #expect(store.questions.map(\.key) == ["A/c1"])
    #expect(store.heldApprovalIDs == ["ap1"])
    let blocker = FileManager.default.temporaryDirectory.appendingPathComponent("dsh-cards-blocker-\(UUID().uuidString)")
    try Data().write(to: blocker)
    defer { try? FileManager.default.removeItem(at: blocker) }
    #expect((try? TranscriptCache(path: blocker.appendingPathComponent("cards.sqlite"))) == nil)
  }
}
