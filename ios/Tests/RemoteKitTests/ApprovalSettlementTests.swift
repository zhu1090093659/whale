import Foundation
import Testing
@testable import RemoteKit
private final class RecordingAnswers: PendingCardAnswerTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var sent: [String] = []
  var methods: [String] { lock.withLock { sent } }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue {
    lock.withLock { sent.append(method) }
    return .object(["ok": .bool(true)])
  }
}
private func settled(_ id: String, session: String) -> JSONValue { approval(id: id, session: session, state: SessionStore.ApprovalPrompt.settledState) }
@Suite("An approval settled on the other side") @MainActor struct ApprovalSettlementTests {
  private func makeStore(cache: TranscriptCache? = nil, answers: (any PendingCardAnswerTransport)? = nil) -> SessionStore { makeTestStore(cache: cache, answerTransport: answers, now: { Date(timeIntervalSince1970: 1_760_000_000) }) }
  @Test("state=settled retires the card it names and leaves the others alone") func settledRetiresOnlyItsOwnCard() async {
    let store = makeStore()
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap2", session: "B"))
    #expect(store.heldApprovalIDs == ["ap1", "ap2"])
    deliver(store, seq: 3, ProtocolV1.Topic.approvalRequest, settled("ap1", session: "A"))
    #expect(store.heldApprovalIDs == ["ap2"])
    #expect(store.pendingApprovalPrompts.map(\.sessionID) == ["B"])
  }
  @Test("the retired card goes off the page and off the roster's waiting list") func settledTakesTheCardOffBothReads() async {
    let store = makeStore()
    await store.open(sessionID: "A")
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    #expect(store.approval?.id == "ap1")
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, settled("ap1", session: "A"))
    #expect(store.approval == nil)
    #expect(store.pendingApprovalPrompts.isEmpty)
  }
  @Test("a settlement for a card this phone never held changes nothing") func settledForAnUnheldCardIsInert() {
    let store = makeStore()
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, settled("ap9", session: "A"))
    #expect(store.heldApprovalIDs.isEmpty)
    #expect(store.errorMessage == nil)
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    #expect(store.heldApprovalIDs == ["ap1"])
  }
  @Test("the retirement sends no decision: it was taken on the other side") func retirementSendsNoDecision() async {
    let answers = RecordingAnswers()
    let store = makeStore(answers: answers)
    await store.open(sessionID: "A")
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    #expect(store.approval?.id == "ap1")
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, settled("ap1", session: "A"))
    #expect(store.approval == nil)
    #expect(answers.methods.isEmpty)
  }
  @Test("a frame without state is the frame it always was") func absentStateAnnouncesTheCard() {
    let store = makeStore()
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    #expect(store.heldApprovalIDs == ["ap1"])
    #expect(store.pendingApprovalPrompts.first?.state == SessionStore.ApprovalPrompt.openState)
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A", summary: "run them twice"))
    #expect(store.heldApprovalIDs == ["ap1"])
    #expect(store.pendingApprovalPrompts.first?.summary == "run them twice")
  }
  @Test("state=open is the same announcement as no state at all") func explicitOpenMatchesAbsent() {
    let store = makeStore()
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A", state: SessionStore.ApprovalPrompt.openState))
    #expect(store.heldApprovalIDs == ["ap1"])
    #expect(store.pendingApprovalPrompts.first?.state == SessionStore.ApprovalPrompt.openState)
  }
  @Test("a state this build does not know is read as open, not as an error") func unknownStateAnnouncesTheCard() {
    let store = makeStore()
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A", state: "queued"))
    #expect(store.heldApprovalIDs == ["ap1"])
    #expect(store.pendingApprovalPrompts.first?.state == "queued")
    #expect(store.errorMessage == nil)
  }
  @Test("a state that is not a string reads as absent, never as a retirement") func malformedStateReadsAsAbsent() {
    let store = makeStore()
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, .object(["id": .string("ap1"), "sessionId": .string("A"), "summary": .string("run the tests"), "toolName": .string("bash"), "state": .int(7)]))
    #expect(store.heldApprovalIDs == ["ap1"])
    #expect(store.pendingApprovalPrompts.first?.state == SessionStore.ApprovalPrompt.openState)
  }
  @Test("a settled frame deletes the row, so the card cannot come back at the next launch") func settledDeletesTheRow() async throws {
    let cache = try TranscriptCache(inMemory: true)
    let store = makeStore(cache: cache)
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    await store.flushCardWrites()
    #expect(try cache.loadPendingCards().approvals.map(\.id) == ["ap1"])
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, settled("ap1", session: "A"))
    await store.flushCardWrites()
    #expect(try cache.loadPendingCards().approvals.isEmpty)
    let relaunched = makeStore(cache: cache)
    await relaunched.restorePendingCards()
    #expect(relaunched.heldApprovalIDs.isEmpty)
  }
}
