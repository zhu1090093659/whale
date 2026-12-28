import Foundation
import Testing
@testable import RemoteKit
private func session(_ id: String, running: Bool = false, parent: String? = nil, origin: String? = nil, updated: Double = 0) -> RemoteSession { RemoteSession(id: id, title: "", updatedAt: updated, agentRunning: running, cwd: "/Users/zcl/code/whale", parentSessionId: parent, origin: origin) }
private func job(_ id: String, owner: String?, status: JobStatus = .running) -> JobView { JobView(id: id, kind: "pty", label: id, status: status, ownerSessionID: owner) }
private func rows(_ sessions: [RemoteSession], query: RosterQuery = RosterQuery(), run: SessionRun? = nil) -> [RosterRow] { Roster.sections(sessions, query: query, run: run).flatMap(\.rows) }
private func drawn(_ sessions: [RemoteSession], _ id: String, run: SessionRun? = nil) -> RosterRow? {
  rows(sessions, run: run).first { $0.id == id }
}
@Suite("row running words") struct RosterRowWordTests {
  @Test("a row working its own turn reads running, and a child under it does not soften that") func ownTurnReadsRunning() {
    let sessions = [session("busy", running: true), session("child", running: true, parent: "busy", origin: RemoteSession.subagentOrigin)]
    let evidence = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: ["child"], jobs: [])
    let busy = drawn(sessions, "busy", run: evidence)
    #expect(busy?.agentRunning == true)
    #expect(busy?.subagentRunning == false)
    #expect(busy?.connectionRunning == false)
    #expect(busy?.isRunning == true)
    #expect(busy?.runningWord == SessionRun.runningPhrase)
  }
  @Test("a row held open only by a child reads running a subagent, from either route") func childOnlyReadsSubagent() {
    let fromRoster = [session("parent"), session("child", running: true, parent: "parent", origin: RemoteSession.subagentOrigin)]
    let rosterHalf = SessionRun(sessions: fromRoster, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    for evidence in [nil, rosterHalf] as [SessionRun?] {
      let parent = drawn(fromRoster, "parent", run: evidence)
      #expect(parent?.agentRunning == false)
      #expect(parent?.subagentRunning == true)
      #expect(parent?.connectionRunning == false)
      #expect(parent?.isRunning == true)
      #expect(parent?.runningWord == SessionRun.subagentPhrase)
    }
    let stale = [session("parent"), session("child", parent: "parent", origin: RemoteSession.subagentOrigin)]
    let watched = SessionRun(sessions: stale, liveTurnSessionID: nil, subagentRunningChildIDs: ["child"], jobs: [])
    let child = drawn(stale, "child", run: watched)
    #expect(child?.subagentRunning == false)
    #expect(child?.isRunning == true)
    #expect(child?.runningWord == SessionRun.runningPhrase)
    #expect(drawn(stale, "parent", run: watched)?.runningWord == SessionRun.subagentPhrase)
  }
  @Test("a row held open by a job or this connection's turn reads running, never a subagent") func connectionWorkReadsRunning() {
    let sessions = [session("turned"), session("jobbed"), session("quiet")]
    let byJob = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [job("j", owner: "jobbed")])
    let jobbed = drawn(sessions, "jobbed", run: byJob)
    #expect(jobbed?.agentRunning == false)
    #expect(jobbed?.subagentRunning == false)
    #expect(jobbed?.connectionRunning == true)
    #expect(jobbed?.isRunning == true)
    #expect(jobbed?.runningWord == SessionRun.runningPhrase)
    let byTurn = SessionRun(sessions: sessions, liveTurnSessionID: "turned", subagentRunningChildIDs: [], jobs: [])
    let turned = drawn(sessions, "turned", run: byTurn)
    #expect(turned?.agentRunning == false)
    #expect(turned?.subagentRunning == false)
    #expect(turned?.connectionRunning == true)
    #expect(turned?.isRunning == true)
    #expect(turned?.runningWord == SessionRun.runningPhrase)
    let quiet = drawn(sessions, "quiet", run: byJob)
    #expect(quiet?.isRunning == false)
    #expect(quiet?.runningWord == nil)
  }
  @Test("the running-only filter and the row's mark read the same set, whichever reason holds it") func theFilterAndTheMarkAgree() {
    let sessions = [session("turned"), session("jobbed"), session("quiet")]
    let byTurn = SessionRun(sessions: sessions, liveTurnSessionID: "turned", subagentRunningChildIDs: [], jobs: [])
    #expect(rows(sessions, query: RosterQuery(runningOnly: true), run: byTurn).map(\.id) == ["turned"])
    let byJob = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [job("j", owner: "jobbed")])
    #expect(rows(sessions, query: RosterQuery(runningOnly: true), run: byJob).map(\.id) == ["jobbed"])
  }
  @Test("with no facts the overlay is the list this function produced before the parameter existed") func theDefaultOverlayIsTheOldList() {
    let sessions = [session("root", updated: 30), session("child", running: true, parent: "root", origin: RemoteSession.subagentOrigin, updated: 20), session("plain", updated: 10)]
    let rosterHalf = SessionRun(sessions: sessions, liveTurnSessionID: nil, subagentRunningChildIDs: [], jobs: [])
    for grouping in RosterGrouping.allCases {
      let query = RosterQuery(grouping: grouping)
      let bare = Roster.sections(sessions, query: query)
      #expect(bare == Roster.sections(sessions, query: query, run: rosterHalf))
    }
    let list = Roster.sections(sessions, query: RosterQuery()).flatMap(\.rows)
    #expect(list.map(\.id) == ["root", "child", "plain"])
    #expect(list.map(\.agentRunning) == [false, true, false])
    #expect(list.map(\.subagentRunning) == [true, false, false])
    #expect(list.map(\.connectionRunning) == [false, false, false])
    #expect(list.map(\.runningWord) == [SessionRun.subagentPhrase, SessionRun.runningPhrase, nil])
    #expect(list.map(\.isRunning) == [true, true, false])
    #expect(list.map(\.depth) == [0, 1, 0])
    #expect(list[1].label == SessionHeader.untitledSubagent)
    #expect(list[1].isSubagent && !list[1].hasName)
    #expect(list.map(\.hasName) == [false, false, false])
    #expect(list.map(\.workspaceShort) == ["whale", "whale", "whale"])
  }
  @Test("the row's mark and the shared word agree on every reason a session can be lit") func theMarkAndTheWordAgree() {
    let sessions = [session("forked"), session("fork", running: true, parent: "forked"), session("spawned"), session("sub", running: true, parent: "spawned", origin: RemoteSession.subagentOrigin), session("watched"), session("jobbed"), session("turned")]
    let run = SessionRun(sessions: sessions, liveTurnSessionID: "turned", subagentRunningChildIDs: ["watched"], jobs: [job("j", owner: "jobbed")])
    let drawnRows = rows(sessions, run: run)
    #expect(drawnRows.count == sessions.count)
    for row in drawnRows {
      #expect(row.runningWord == run.word(row.id))
      #expect(row.subagentRunning == run.isChildOnly(row.id))
      #expect(row.isRunning == run.isRunning(row.id))
    }
    #expect(drawn(sessions, "forked", run: run)?.runningWord == SessionRun.runningPhrase)
    #expect(drawn(sessions, "forked", run: run)?.connectionRunning == true)
    #expect(drawn(sessions, "spawned", run: run)?.runningWord == SessionRun.subagentPhrase)
    #expect(drawn(sessions, "watched", run: run)?.runningWord == SessionRun.runningPhrase)
    #expect(drawn(sessions, "jobbed", run: run)?.runningWord == SessionRun.runningPhrase)
    #expect(drawn(sessions, "turned", run: run)?.runningWord == SessionRun.runningPhrase)
    #expect(run.runningSubagentIDs(of: "forked").isEmpty)
    #expect(run.runningSubagentIDs(of: "spawned") == ["sub"])
  }
}
