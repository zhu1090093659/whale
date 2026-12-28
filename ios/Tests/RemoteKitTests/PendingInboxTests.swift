import Foundation
import Testing
@testable import RemoteKit
private func row(_ id: String, running: Bool = false, title: String = "", cwd: String? = "/Users/zcl/code/whale", parent: String? = nil, origin: String? = nil, archived: Bool? = nil) -> RemoteSession { RemoteSession(id: id, title: title, updatedAt: 0, agentRunning: running, cwd: cwd, parentSessionId: parent, origin: origin, archived: archived) }
private func run(_ sessions: [RemoteSession], live: String? = nil, children: Set<String> = [], jobs: [JobView] = []) -> SessionRun { SessionRun(sessions: sessions, liveTurnSessionID: live, subagentRunningChildIDs: children, jobs: jobs) }
private func job(_ id: String, owner: String?) -> JobView { JobView(id: id, kind: "pty", label: id, status: .running, ownerSessionID: owner) }
private func ask(_ session: String, call: String = "c1", state: String = "open", questions: [RemoteQuestion] = [RemoteQuestion(id: "q1", question: "Which way?", header: "Follow behaviour")]) -> QuestionRequest { QuestionRequest(sessionID: session, callID: call, state: state, questions: questions) }
private func question(_ text: String, header: String? = nil) -> RemoteQuestion { RemoteQuestion(id: "q1", question: text, header: header) }
private func approval(_ id: String, session: String, summary: String = "run the tests", tool: String = "bash") -> SessionStore.ApprovalPrompt { SessionStore.ApprovalPrompt(id: id, sessionID: session, summary: summary, toolName: tool) }
private func drawnRows(_ sessions: [RemoteSession], run: SessionRun, pending: PendingInbox) -> [RosterRow] { Roster.sections(sessions, query: RosterQuery(), run: run, pending: pending).first?.rows ?? [] }
@Suite("the roster's waiting facts") struct PendingInboxTests {
  @Test("a host with nothing running and nothing waiting is one empty answer") func emptyHost() {
    let sessions = [row("a"), row("b")]
    let inbox = PendingInbox.build(sessions: sessions, questions: [], approvals: [], names: [:], run: run(sessions))
    #expect(inbox.isEmpty)
    #expect(inbox.waitingCount == 0)
    #expect(inbox.runningCount == 0)
    #expect(inbox.items.isEmpty)
    #expect(inbox.waitingSessionIDs.isEmpty)
  }
  @Test("the running count is the run's answer and not a second reading of agentRunning") func runningCountDefersToTheRun() {
    let sessions = [row("a", running: true), row("b")]
    let blind = PendingInbox.build(sessions: sessions, questions: [], approvals: [], names: [:], run: run([]))
    #expect(blind.runningCount == 0)
    let told = PendingInbox.build(sessions: sessions, questions: [], approvals: [], names: [:], run: run(sessions))
    #expect(told.runningCount == 1)
  }
  @Test("the count is the number of rows that draw the running badge") func countMatchesTheDrawnBadges() {
    let sessions = [row("host"), row("turn"), row("child", parent: "host", origin: RemoteSession.subagentOrigin), row("job"), row("idle"), row("gone", archived: true)]
    let shapes: [(String, SessionRun)] = [("the host's own answer", run(sessions)), ("this connection's live turn", run(sessions, live: "turn")), ("a watched subagent", run(sessions, children: ["child"])), ("a job the host attributes", run(sessions, jobs: [job("j1", owner: "job")]))]
    for (name, evidence) in shapes {
      let inbox = PendingInbox.build(sessions: sessions, questions: [], approvals: [], names: [:], run: evidence)
      let drawn = drawnRows(sessions, run: evidence, pending: inbox).filter(\.isRunning)
      #expect(inbox.runningCount == drawn.count, "\(name): \(inbox.runningCount) vs \(drawn.count)")
      if name != "the host's own answer" { #expect(inbox.runningCount >= 1, "\(name) lit no row at all") }
    }
    let archivedOnly = [row("gone", running: true, archived: true)]
    let hidden = PendingInbox.build(sessions: archivedOnly, questions: [], approvals: [], names: [:], run: run(archivedOnly))
    #expect(hidden.runningCount == 0)
    #expect(drawnRows(archivedOnly, run: run(archivedOnly), pending: hidden).isEmpty)
  }
  @Test("the waiting count counts sessions, and the list counts cards") func waitingCountsSessions() {
    let sessions = [row("a"), row("b")]
    let inbox = PendingInbox.build(sessions: sessions, questions: [ask("a", call: "c1"), ask("a", call: "c2"), ask("b")], approvals: [], names: [:], run: run(sessions))
    #expect(inbox.questions.count == 3)
    #expect(inbox.waitingCount == 2)
    #expect(inbox.waitingSessionIDs == ["a", "b"])
  }
  @Test("a session with a card waiting is marked, and the mark alone never lights the row") func theMarkIsNotAReasonToRun() {
    let sessions = [row("a"), row("b")]
    let evidence = run(sessions)
    let inbox = PendingInbox.build(sessions: sessions, questions: [ask("b")], approvals: [], names: [:], run: evidence)
    let rows = drawnRows(sessions, run: evidence, pending: inbox)
    #expect(rows.first { $0.id == "b" }?.waitingOnYou == true)
    #expect(rows.first { $0.id == "a" }?.waitingOnYou == false)
    #expect(rows.first { $0.id == "b" }?.isRunning == false)
    #expect(rows.first { $0.id == "b" }?.runningWord == nil)
  }
  @Test("with no waiting facts handed in, no row is marked") func noFactsMeansNoMark() {
    let sessions = [row("a")]
    let rows = Roster.sections(sessions, query: RosterQuery()).first?.rows ?? []
    #expect(rows.map(\.waitingOnYou) == [false])
  }
  @Test("each approval id gets its own row, even when one session has several open cards") func oneApprovalRowPerApproval() {
    let sessions = [row("a"), row("b")]
    let inbox = PendingInbox.build(sessions: sessions, questions: [], approvals: [approval("ap1", session: "a", summary: "run the tests once"), approval("ap2", session: "b", summary: "read the logs"), approval("ap3", session: "a", summary: "run the tests twice")], names: [:], run: run(sessions))
    #expect(inbox.approvals.count == 3)
    #expect(inbox.waitingCount == 2)
    #expect(inbox.approvals.map(\.key) == ["ap1", "ap2", "ap3"])
    #expect(Set(inbox.approvals.map(\.id)).count == 3)
    let secondForA = inbox.approvals.filter { $0.sessionID == "a" }.last
    #expect(secondForA?.key == "ap3")
    #expect(secondForA?.headline == "run the tests twice")
    #expect(secondForA?.detail == "bash")
  }
  @Test("an approval the host did not describe still says what it is asking") func undescribedApproval() {
    let sessions = [row("a")]
    let inbox = PendingInbox.build(sessions: sessions, questions: [], approvals: [approval("ap1", session: "a", summary: "   ", tool: " ")], names: [:], run: run(sessions))
    let item = inbox.approvals.first
    #expect(item?.headline == "A tool is asking for permission")
    #expect(item?.detail == nil)
  }
  @Test("a question's row is the question, and the card's size rides beside it") func questionHeadlineAndSize() {
    let sessions = [row("a")]
    let many = ask("a", questions: [question("First decision"), question("Second decision"), question("Third decision")])
    let one = ask("a", call: "c2")
    let inbox = PendingInbox.build(sessions: sessions, questions: [many, one], approvals: [], names: [:], run: run(sessions))
    #expect(inbox.questions.map(\.headline) == ["First decision", "Which way?"])
    #expect(inbox.questions.map(\.detail) == ["Question 1 of 3", nil])
    #expect(inbox.questions.map(\.key) == ["a/c1", "a/c2"])
  }
  @Test("a request whose question is blank is named by its header, then by the one word there is") func blankQuestionFallbacks() {
    let sessions = [row("a")]
    let headed = ask("a", questions: [question("   ", header: "Follow behaviour")])
    let bare = ask("a", call: "c2", questions: [])
    let inbox = PendingInbox.build(sessions: sessions, questions: [headed, bare], approvals: [], names: [:], run: run(sessions))
    #expect(inbox.questions.map(\.headline) == ["Follow behaviour", "A question is waiting"])
  }
  @Test("a card for a session the roster does not hold is listed and marks nothing") func cardForAnUnlistedSession() {
    let sessions = [row("a")]
    let named = ask("ghost", call: "c1")
    let unnamed = ask("lost", call: "c2")
    let inbox = PendingInbox.build(sessions: sessions, questions: [named, unnamed], approvals: [], names: ["ghost": "Ghost session"], run: run(sessions))
    #expect(inbox.waitingCount == 2)
    #expect(inbox.questions.map(\.sessionLabel) == ["Ghost session", SessionHeader.untitled])
    #expect(drawnRows(sessions, run: run(sessions), pending: inbox).allSatisfy { !$0.waitingOnYou })
  }
  @Test("a card is named for its session by the roster's own naming rule") func labelFollowsTheRosterRule() {
    let sessions = [row("a", title: "release train", cwd: "/Users/dev/release-branch"), row("b", cwd: "/Users/dev/shared-kit"), row("c", cwd: nil)]
    let inbox = PendingInbox.build(sessions: sessions, questions: [ask("a"), ask("b", call: "c2"), ask("c", call: "c3")], approvals: [], names: ["a": "release train (renamed)"], run: run(sessions))
    #expect(inbox.questions.map(\.sessionLabel) == ["release train (renamed)", "shared-kit", SessionHeader.untitled])
  }
  @Test("the two lists are in arrival order, oldest first") func arrivalOrder() {
    let sessions = [row("a"), row("b"), row("c")]
    let inbox = PendingInbox.build(sessions: sessions, questions: [ask("c", call: "c1"), ask("a", call: "c2")], approvals: [approval("ap1", session: "b"), approval("ap2", session: "a")], names: [:], run: run(sessions))
    #expect(inbox.questions.map(\.sessionID) == ["c", "a"])
    #expect(inbox.approvals.map(\.sessionID) == ["b", "a"])
    #expect(Set(inbox.items.map(\.id)).count == inbox.items.count)
  }
}
private final class InboxClock {
  var now = Date(timeIntervalSince1970: 1_760_000_000)
  func advance(_ seconds: TimeInterval) { now = now.addingTimeInterval(seconds) }
}
@Suite("the waiting list off the store") @MainActor struct PendingInboxStoreTests {
  private func makeStore(_ clock: InboxClock) -> SessionStore { makeTestStore(now: { clock.now }) }
  private func deliverQuestion(_ store: SessionStore, seq: Int, session: String, call: String = "c1") {
    store.apply(seq: seq, topic: ProtocolV1.Topic.questionRequest, payload: .object(["sessionId": .string(session), "callId": .string(call), "state": .string("open"), "questions": .array([.object(["id": .string("q1"), "question": .string("Which way?")])])]))
  }
  private func deliverApproval(_ store: SessionStore, seq: Int, id: String, session: String, summary: String = "run the tests") { store.apply(seq: seq, topic: ProtocolV1.Topic.approvalRequest, payload: .object(["id": .string(id), "sessionId": .string(session), "summary": .string(summary), "toolName": .string("bash")])) }
  private func inbox(_ store: SessionStore, sessions: [RemoteSession], run: SessionRun? = nil) -> PendingInbox {
    PendingInbox.build(sessions: sessions, questions: store.questions, approvals: store.pendingApprovalPrompts, names: store.titles, run: run ?? SessionRun(sessions: sessions, liveTurnSessionID: store.turnRunning ? store.selectedSessionID : nil, subagentRunningChildIDs: [], jobs: []))
  }
  @Test("a card the operator closed on its page is still a card waiting on them") func closedCardStillWaits() {
    let store = makeStore(InboxClock())
    deliverQuestion(store, seq: 1, session: "a")
    let request = store.questions[0]
    store.hideQuestion(request)
    #expect(store.isQuestionHidden(request))
    let answer = inbox(store, sessions: [row("a")])
    #expect(answer.questions.map(\.key) == ["a/c1"])
    #expect(answer.waitingCount == 1)
  }
  @Test("every session's approval is listed while another session is open") func approvalsAcrossSessions() async {
    let store = makeStore(InboxClock())
    deliverApproval(store, seq: 1, id: "ap1", session: "a")
    deliverApproval(store, seq: 2, id: "ap2", session: "b")
    await store.open(sessionID: "a")
    #expect(store.approval?.sessionID == "a")
    #expect(store.pendingApprovalPrompts.map(\.sessionID) == ["a", "b"])
    let answer = inbox(store, sessions: [row("a"), row("b")])
    #expect(answer.approvals.map(\.sessionID) == ["a", "b"])
    #expect(answer.waitingCount == 2)
  }
  @Test("an approval past the protocol's window leaves the list the page stopped drawing") func expiredApprovalLeavesTheList() {
    let clock = InboxClock()
    let store = makeStore(clock)
    deliverApproval(store, seq: 1, id: "ap1", session: "a")
    clock.advance(SessionStore.approvalTimeout - 1)
    #expect(store.pendingApprovalPrompts.count == 1)
    #expect(!inbox(store, sessions: [row("a")]).isEmpty)
    clock.advance(2)
    #expect(store.approval == nil)
    #expect(store.pendingApprovalPrompts.isEmpty)
    #expect(inbox(store, sessions: [row("a")]).isEmpty)
  }
  @Test("an announcement replayed for the same card updates the row instead of adding one") func reannouncementUpdatesTheRow() {
    let store = makeStore(InboxClock())
    deliverApproval(store, seq: 1, id: "ap1", session: "a", summary: "run the tests once")
    deliverApproval(store, seq: 2, id: "ap1", session: "a", summary: "run the tests twice")
    let answer = inbox(store, sessions: [row("a")])
    #expect(answer.approvals.count == 1)
    #expect(answer.approvals.first?.headline == "run the tests twice")
  }
}
