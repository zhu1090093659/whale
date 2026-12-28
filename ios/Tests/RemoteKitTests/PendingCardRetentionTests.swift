import Foundation
import Testing
@testable import RemoteKit
private final class TestClock {
  var now = Date(timeIntervalSince1970: 1_760_000_000)
  func advance(_ seconds: TimeInterval) { now = now.addingTimeInterval(seconds) }
}
@Suite("Pending cards outlive the session page") @MainActor struct PendingCardRetentionTests {
  private func makeStore(_ clock: TestClock) -> SessionStore { makeTestStore(now: { clock.now }) }
  @Test("a question raised in A survives open(B) and open(A)") func questionSurvivesASessionSwitch() async {
    let store = makeStore(TestClock())
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    #expect(store.questions.map(\.key) == ["A/c1"])
    await store.open(sessionID: "B")
    #expect(store.selectedSessionID == "B")
    #expect(store.questions.map(\.key) == ["A/c1"])
    await store.open(sessionID: "A")
    #expect(store.questions.map(\.key) == ["A/c1"])
  }
  @Test("a question survives leaving the session page") func questionSurvivesLeavingThePage() async {
    let store = makeStore(TestClock())
    await store.open(sessionID: "A")
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    store.closeSession(sessionID: "A")
    #expect(store.selectedSessionID == nil)
    #expect(store.questions.map(\.key) == ["A/c1"])
  }
  @Test("a settled frame still removes its own card and leaves the others") func settledRemovesOnlyItsOwnCard() {
    let store = makeStore(TestClock())
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    deliver(store, seq: 2, ProtocolV1.Topic.questionRequest, question(session: "B", call: "c1"))
    #expect(store.questions.map(\.key) == ["A/c1", "B/c1"])
    deliver(store, seq: 3, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1", state: QuestionRequest.settledState))
    #expect(store.questions.map(\.key) == ["B/c1"])
  }
  @Test("a settled frame for a card this phone never held changes nothing") func settledForAnUnknownCardIsInert() {
    let store = makeStore(TestClock())
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c9", state: QuestionRequest.settledState))
    #expect(store.questions.isEmpty)
  }
  @Test("the same call id is updated in place rather than stacked") func sameCallIdUpdatesInPlace() {
    let store = makeStore(TestClock())
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    deliver(store, seq: 2, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1", state: "continued", ask: "Still which way?"))
    #expect(store.questions.count == 1)
    #expect(store.questions.first?.state == QuestionRequest.State.continued.rawValue)
    #expect(store.questions.first?.questions.first?.question == "Still which way?")
  }
  @Test("two sessions can hold a question at the same time") func twoSessionsHoldCardsAtOnce() {
    let store = makeStore(TestClock())
    deliver(store, seq: 1, ProtocolV1.Topic.questionRequest, question(session: "A", call: "c1"))
    deliver(store, seq: 2, ProtocolV1.Topic.questionRequest, question(session: "B", call: "c2"))
    #expect(store.questions.map(\.key) == ["A/c1", "B/c2"])
  }
  @Test("an approval is kept for its own session across a switch") func approvalSurvivesASessionSwitch() async {
    let store = makeStore(TestClock())
    await store.open(sessionID: "A")
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    #expect(store.approval?.id == "ap1")
    await store.open(sessionID: "B")
    #expect(store.approval == nil)
    #expect(store.heldApprovalIDs == ["ap1"])
    await store.open(sessionID: "A")
    #expect(store.approval?.id == "ap1")
    #expect(store.approval?.sessionID == "A")
  }
  @Test("an approval survives leaving the session page") func approvalSurvivesLeavingThePage() async {
    let store = makeStore(TestClock())
    await store.open(sessionID: "A")
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    store.closeSession(sessionID: "A")
    #expect(store.approval == nil)
    #expect(store.heldApprovalIDs == ["ap1"])
    await store.open(sessionID: "A")
    #expect(store.approval?.id == "ap1")
  }
  @Test("the same approval id is updated in place rather than stacked") func sameApprovalIdUpdatesInPlace() async {
    let store = makeStore(TestClock())
    await store.open(sessionID: "A")
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A", summary: "run the tests twice"))
    #expect(store.heldApprovalIDs == ["ap1"])
    #expect(store.approval?.summary == "run the tests twice")
  }
  @Test("an approval past the protocol's two minutes is no longer answerable") func approvalExpiresAfterTwoMinutes() async {
    let clock = TestClock()
    let store = makeStore(clock)
    await store.open(sessionID: "A")
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    #expect(store.approval?.id == "ap1")
    clock.advance(SessionStore.approvalTimeout - 1)
    #expect(store.approval?.id == "ap1")
    clock.advance(2)
    #expect(store.approval == nil)
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap2", session: "A"))
    #expect(store.heldApprovalIDs == ["ap2"])
  }
  @Test("an approval of a session that is not open never renders") func closedSessionApprovalDoesNotRender() async {
    let clock = TestClock()
    let store = makeStore(clock)
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    #expect(store.approval == nil)
    #expect(store.heldApprovalIDs == ["ap1"])
  }
  @Test("resolving one approval removes only that card") func resolvingOneApprovalLeavesTheOthers() async {
    let store = makeStore(TestClock())
    deliver(store, seq: 1, ProtocolV1.Topic.approvalRequest, approval(id: "ap1", session: "A"))
    deliver(store, seq: 2, ProtocolV1.Topic.approvalRequest, approval(id: "ap2", session: "B"))
    await store.open(sessionID: "A")
    await store.resolveApproval("allowed-once")
    #expect(store.approval?.id == "ap1")
    #expect(Set(store.heldApprovalIDs) == Set(["ap1", "ap2"]))
    #expect(store.errorMessage?.hasPrefix("approval.resolve: ") == true)
  }
  @Test("hello declares approvals.v1, appended after every existing capability") func helloAnnouncesApprovals() throws {
    #expect(ProtocolV1.approvalsCapability == "approvals.v1")
    #expect(ProtocolV1.clientCapabilities.dropLast(28).last == ProtocolV1.approvalsCapability)
    #expect(ProtocolV1.clientCapabilities.dropLast(29) == ["session.stream.v1", "session.snapshot.trim.v1", "session.snapshot.page.v1", "questions.v1", "board.v1", "subagent.thread.v1", "jobs.v1", "delta.v1", "session.deep-history.v1", "agents.v1"])
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text.contains(##""cap":["session.stream.v1","session.snapshot.trim.v1","session.snapshot.page.v1","questions.v1","board.v1","subagent.thread.v1","jobs.v1","delta.v1","session.deep-history.v1","agents.v1","approvals.v1","frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"##))
  }
}
