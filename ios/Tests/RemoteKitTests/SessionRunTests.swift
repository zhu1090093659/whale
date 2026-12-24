import Foundation
import Testing
@testable import RemoteKit
private func row(_ id: String, running: Bool = false, parent: String? = nil, origin: String? = nil, updated: Double = 0) -> RemoteSession { RemoteSession(id: id, title: "", updatedAt: updated, agentRunning: running, cwd: "/Users/zcl/code/whale", parentSessionId: parent, origin: origin) }
private func job(_ id: String, owner: String?, status: JobStatus = .running) -> JobView { JobView(id: id, kind: "pty", label: id, status: status, ownerSessionID: owner) }
@Suite("session run rule") struct SessionRunTests {
  @Test("the host's own answer lights the session and every ancestor above it") func hostAnswerLightsTheLineage() {
    let sessions = [row("root"), row("middle", parent: "root"), row("leaf", running: true, parent: "middle")]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    #expect(run.runningIDs == ["leaf", "middle", "root"])
    #expect(run.isRunning("leaf"))
    #expect(run.isRunning("root"))
    #expect(!run.isRunning("other"))
    #expect(run.extraRunningIDs.isEmpty)
  }
  @Test("the turn this connection started lights a session the roster has not sent yet") func liveTurnLightsARosterStranger() {
    let stranger = SessionRun(sessions: [row("known")], liveTurnSessionID: "fresh", subagentRunningChildIDs: [], jobs: [])
    #expect(stranger.isRunning("fresh"))
    #expect(stranger.runningIDs == ["fresh"])
    #expect(stranger.extraRunningIDs == ["fresh"])
    #expect(stranger.word("fresh") == "running")
    #expect(!stranger.isRunning("known"))
    let stale = SessionRun(sessions: [row("known")], liveTurnSessionID: "known", subagentRunningChildIDs: [], jobs: [])
    #expect(stale.isRunning("known"))
    #expect(stale.word("known") == "running")
  }
  @Test("a child still working lights itself and every ancestor, whatever the host says about them") func aWorkingChildLightsItsAncestors() {
    let sessions = [row("grand"), row("parent", parent: "grand"), row("child", parent: "parent", origin: RemoteSession.subagentOrigin)]
    #expect(!sessions[1].agentRunning)
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: ["child"], jobs: [])
    #expect(run.runningIDs == ["child", "parent", "grand"])
    #expect(run.isRunning("parent"))
    #expect(run.extraRunningIDs == ["child", "parent", "grand"])
    #expect(run.word("parent") == "running a subagent")
  }
  @Test("an active job lights the session that owns it, including one being wound down") func anActiveJobLightsItsOwner() {
    let run = SessionRun(sessions: [row("stopping"), row("settled")], liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [job("j-stopping", owner: "stopping", status: .stopping), job("j-done", owner: "settled", status: .completed)])
    #expect(run.isRunning("stopping"))
    #expect(!run.isRunning("settled"))
    #expect(run.word("stopping") == "running")
    #expect(run.word("settled") == nil)
  }
  @Test("work the host attributes to no session lights no row") func unownedWorkLightsNothing() {
    let run = SessionRun(sessions: [row("a"), row("b")], liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [job("j-unowned", owner: nil), job("j-empty", owner: "", status: .running)])
    #expect(run.runningIDs.isEmpty)
    #expect(run.extraRunningIDs.isEmpty)
    #expect(!run.isRunning("a"))
    #expect(run.word("a") == nil)
  }
  @Test("a parent chain stops at the roster's edge and at the first repeat") func chainsStopAtTheEdgeAndAtALoop() {
    let orphaned = SessionRun(sessions: [row("orphan", parent: "gone")], liveTurnSessionID: nil, subagentRunningChildIDs: ["orphan"], jobs: [])
    #expect(orphaned.runningIDs == ["orphan"])
    #expect(SessionRun(sessions: [row("orphan", running: true, parent: "gone")], liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: []).runningIDs == ["orphan"])
    let looped = SessionRun(sessions: [row("a", parent: "b"), row("b", parent: "a")], liveTurnSessionID: "a", subagentRunningChildIDs: [], jobs: [])
    #expect(looped.runningIDs == ["a", "b"])
  }
  @Test("the word names the evidence that is standing, and says nothing when there is none") func theWordNamesTheEvidence() {
    let sessions = [row("own", running: true), row("idle"), row("child", parent: "idle", origin: RemoteSession.subagentOrigin), row("jobbed"), row("both", running: true), row("both-child", parent: "both", origin: RemoteSession.subagentOrigin)]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: ["child", "both-child"], jobs: [job("j", owner: "jobbed")])
    #expect(run.word("own") == "running")
    #expect(run.word("idle") == "running a subagent")
    #expect(run.word("child") == "running")
    #expect(run.runningSubagentIDs(of: "child").isEmpty)
    #expect(run.word("jobbed") == "running")
    #expect(run.word("both") == "running")
    #expect(run.word("quiet") == nil)
    #expect(run.word("") == nil)
  }
  @Test("one construction answers every later query") func oneConstructionAnswersEveryQuery() {
    var sessions = [row("root")]
    for index in 0..<300 { sessions.append(row("s" + String(index), parent: "root")) }
    var jobs: [JobView] = []
    for index in 0..<300 where index.isMultiple(of: 2) { jobs.append(job("j" + String(index), owner: "s" + String(index))) }
    let run = SessionRun(sessions: sessions, liveTurnSessionID: "s1", subagentRunningChildIDs: ["s3"], jobs: jobs)
    #expect(run.runningIDs.count == 153)
    #expect(run.runningSubagentIDs(of: "root") == ["s3"])
    #expect(run.isRunning("root"))
    #expect(run.isRunning("s0"))
    #expect(run.isRunning("s1"))
    #expect(run.isRunning("s3"))
    #expect(!run.isRunning("s5"))
    for id in run.runningIDs { #expect(run.isRunning(id)) }
    let byTurn = SessionRun(sessions: [row("x")], liveTurnSessionID: "x", subagentRunningChildIDs: [], jobs: [])
    let byJob = SessionRun(sessions: [row("y")], liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [job("j", owner: "x")])
    #expect(byTurn == byJob)
  }
}
@Suite("subagent runs under a session") struct SubagentRunCountTests {
  @Test("a working grandchild is one run under its grandparent, and the idle child is not one") func aGrandchildIsOneRunUnderItsGrandparent() {
    let sessions = [row("root"), row("child", parent: "root", origin: RemoteSession.subagentOrigin), row("grand", running: true, parent: "child", origin: RemoteSession.subagentOrigin)]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    #expect(run.runningSubagentIDs(of: "root") == ["grand"])
    #expect(run.runningSubagentIDs(of: "root").count == 1)
    #expect(run.word("root") == SessionRun.subagentPhrase)
    #expect(run.runningSubagentIDs(of: "child") == ["grand"])
    #expect(run.runningSubagentIDs(of: "grand").isEmpty)
  }
  @Test("a working subagent counts under its parent, and a working fork does not") func aWorkingSubagentCountsAndAWorkingForkDoesNot() {
    let sessions = [row("parent"), row("subagent", running: true, parent: "parent", origin: RemoteSession.subagentOrigin), row("fork", running: true, parent: "parent")]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    #expect(run.runningSubagentIDs(of: "parent") == ["subagent"])
    #expect(run.isRunning("parent"))
    #expect(run.word("parent") == SessionRun.subagentPhrase)
    #expect(run.runningSubagentIDs(of: "fork").isEmpty)
    #expect(run.runningSubagentIDs(of: "subagent").isEmpty)
  }
  @Test("a run rebuilt from a baseline counts while the roster says it is working") func aRestoredRunCounts() {
    let restored = SessionRun(sessions: [row("parent"), row("child", running: true, parent: "parent", origin: RemoteSession.subagentOrigin)], liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    #expect(restored.runningSubagentIDs(of: "parent") == ["child"])
  }
  @Test("a run this connection watched start counts while its row carries no origin") func aWatchedRunNeedsNoOrigin() {
    let watched = SessionRun(sessions: [row("parent"), row("child", parent: "parent")], liveTurnSessionID: nil, subagentRunningChildIDs: ["child"], jobs: [])
    #expect(watched.runningSubagentIDs(of: "parent") == ["child"])
    let unlisted = SessionRun(sessions: [row("parent")], liveTurnSessionID: nil, subagentRunningChildIDs: ["child"], jobs: [])
    #expect(unlisted.runningSubagentIDs(of: "parent").isEmpty)
    #expect(unlisted.isRunning("child"))
  }
  @Test("a family with nothing working has no runs under it") func aQuietFamilyCountsNothing() {
    let run = SessionRun(sessions: [row("root"), row("child", parent: "root"), row("settled", parent: "root")], liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [job("j-done", owner: "settled", status: .completed)])
    for id in ["root", "child", "settled", "stranger", ""] { #expect(run.runningSubagentIDs(of: id).isEmpty) }
  }
  @Test("a session's own turn and its own jobs are runs under neither it nor its ancestors") func ownTurnAndOwnJobsAreNotRuns() {
    let run = SessionRun(sessions: [row("root"), row("worker", parent: "root"), row("child", parent: "worker")], liveTurnSessionID: "worker", subagentRunningChildIDs: [], jobs: [job("j", owner: "worker")])
    #expect(run.isRunning("worker"))
    #expect(run.word("worker") == SessionRun.runningPhrase)
    #expect(run.runningSubagentIDs(of: "worker").isEmpty)
    #expect(run.runningSubagentIDs(of: "root").isEmpty)
  }
}
@Suite("what counts as another agent") struct AnotherAgentTests {
  @Test("a working fork lights its parent without naming an agent") func aWorkingForkNamesNoAgent() {
    let sessions = [row("parent"), row("fork", running: true, parent: "parent")]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    #expect(run.isRunning("parent"))
    #expect(run.word("parent") == SessionRun.runningPhrase)
    #expect(!run.isChildOnly("parent"))
    #expect(run.word("fork") == SessionRun.runningPhrase)
    #expect(run.runningSubagentIDs(of: "parent").isEmpty)
  }
  @Test("a working subagent names an agent, at every depth above it") func aWorkingSubagentNamesAnAgent() {
    let sessions = [row("grand"), row("parent", parent: "grand", origin: RemoteSession.subagentOrigin), row("child", running: true, parent: "parent", origin: RemoteSession.subagentOrigin)]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    #expect(run.word("parent") == SessionRun.subagentPhrase)
    #expect(run.word("grand") == SessionRun.subagentPhrase)
    #expect(run.isChildOnly("parent"))
    #expect(run.isChildOnly("grand"))
    #expect(run.word("child") == SessionRun.runningPhrase)
    #expect(run.runningSubagentIDs(of: "parent") == ["child"])
    #expect(run.runningSubagentIDs(of: "grand") == ["child"])
  }
  @Test("a fork under one row and a subagent under another each answer for themselves") func aForkAndASubagentKeepTheirOwnWording() {
    let sessions = [row("forked"), row("fork", running: true, parent: "forked"), row("spawned"), row("sub", running: true, parent: "spawned", origin: RemoteSession.subagentOrigin)]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    #expect(run.word("forked") == SessionRun.runningPhrase)
    #expect(run.word("spawned") == SessionRun.subagentPhrase)
    #expect(run.runningSubagentIDs(of: "forked").isEmpty)
    #expect(run.runningSubagentIDs(of: "spawned") == ["sub"])
  }
  @Test("a run this connection watched start names an agent with no origin on its row") func aWatchedStartNamesAnAgent() {
    let sessions = [row("parent"), row("child", parent: "parent")]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: ["child"], jobs: [])
    #expect(run.word("parent") == SessionRun.subagentPhrase)
    #expect(run.isChildOnly("parent"))
    #expect(run.word("child") == SessionRun.runningPhrase)
    #expect(!run.isChildOnly("child"))
    #expect(run.runningSubagentIDs(of: "parent") == ["child"])
    #expect(run.runningSubagentIDs(of: "child").isEmpty)
  }
  @Test("this connection's turn and a job light rows without naming an agent anywhere") func connectionWorkNamesNoAgentAnywhere() {
    let sessions = [row("root"), row("worker", parent: "root")]
    let byTurn = SessionRun(sessions: sessions, liveTurnSessionID: "worker", subagentRunningChildIDs: [], jobs: [])
    let byJob = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [job("j", owner: "worker")])
    for run in [byTurn, byJob] {
      #expect(run.isRunning("worker"))
      #expect(run.isRunning("root"))
      #expect(run.word("worker") == SessionRun.runningPhrase)
      #expect(run.word("root") == SessionRun.runningPhrase)
      #expect(!run.isChildOnly("worker"))
      #expect(!run.isChildOnly("root"))
      #expect(run.runningSubagentIDs(of: "root").isEmpty)
    }
  }
}
@Suite("roster over the run rule") struct RosterOverSessionRunTests {
  @Test("the roster overload is the roster half of the one rule") func theRosterOverloadIsTheRosterHalf() {
    let sessions = [row("root"), row("child", running: true, parent: "root"), row("idle")]
    #expect(Roster.runningIDs(sessions) == ["child", "root"])
    #expect(Roster.runningIDs(sessions) == SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: []).runningIDs)
    #expect(Roster.runningIDs([]).isEmpty)
  }
  @Test("the overlay lights a row the roster has not caught up with, and changes nothing without it") func theOverlayLightsWhatTheRosterCannotSee() {
    let sessions = [row("idle"), row("quiet")]
    #expect(Roster.sections(sessions, query: RosterQuery(runningOnly: true)).isEmpty)
    #expect(Roster.sections(sessions, query: RosterQuery()) == Roster.sections(sessions, query: RosterQuery(), run: SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])))
    let rows = Roster.sections(sessions, query: RosterQuery(runningOnly: true), run: SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: ["idle"], jobs: [])).first?.rows ?? []
    #expect(rows.map { $0.id } == ["idle"])
    #expect(rows.first?.isRunning == true)
    #expect(rows.first?.subagentRunning == false)
  }
}
@Suite("live card over the run rule") struct SessionActivityOverSessionRunTests {
  private let now = Date(timeIntervalSince1970: 1_760_000_000)
  private func facts(sessions: [RemoteSession], liveTurnSessionID: String? = nil, subagentRunningChildIDs: Set<String> = [], jobs: [JobView] = []) -> SessionActivityFacts { SessionActivityFacts(sessions: sessions, questions: [], link: .live(paired: true), liveTurnSessionID: liveTurnSessionID, subagentRunningChildIDs: subagentRunningChildIDs, jobs: jobs) }
  @Test("the connection's facts default to nothing, which is the card's old answer") func defaultsAreTheOldAnswer() {
    let shorthand = SessionActivityFacts(sessions: [row("s")], questions: [], link: .live(paired: true), turnEnd: nil)
    let explicit = facts(sessions: [row("s")])
    #expect(shorthand == explicit)
    #expect(shorthand.liveTurnSessionID == nil)
    #expect(shorthand.subagentRunningChildIDs.isEmpty)
    #expect(shorthand.jobs.isEmpty)
    #expect(shorthand.run == SessionRun(sessions: shorthand.sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: []))
    #expect(SessionActivity.state(for: "s", from: shorthand, asOf: now).phase == .ended)
  }
  @Test("a child or a job or a live turn keeps the card running") func connectionEvidenceKeepsTheCardRunning() {
    let roster = [row("parent"), row("child", parent: "parent", origin: RemoteSession.subagentOrigin)]
    let childFacts = facts(sessions: roster, subagentRunningChildIDs: ["child"])
    #expect(SessionActivity.state(for: "parent", from: childFacts, asOf: now).phase == .running)
    #expect(SessionActivity.state(for: "child", from: childFacts, asOf: now).phase == .running)
    #expect(SessionActivity.state(for: "parent", from: childFacts, asOf: now).runningCount == 1)
    #expect(Set(SessionActivity.selection(from: childFacts)) == ["parent", "child"])
    #expect(SessionActivity.state(for: "parent", from: facts(sessions: roster), asOf: now).phase == .ended)
    let liveFacts = facts(sessions: [row("s")], liveTurnSessionID: "s")
    #expect(SessionActivity.state(for: "s", from: liveFacts, asOf: now).phase == .running)
    let jobFacts = facts(sessions: [row("held")], jobs: [job("j", owner: "held")])
    #expect(SessionActivity.state(for: "held", from: jobFacts, asOf: now).phase == .running)
    #expect(SessionActivity.selection(from: jobFacts) == ["held"])
  }
}
