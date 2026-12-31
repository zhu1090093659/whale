import Foundation
import Testing
@testable import RemoteKit
private func listPayload(_ rows: [[String: JSONValue]]) -> JSONValue { .object(["sessions": .array(rows.map { .object($0) })]) }
private func sectionRows(_ sessions: [RemoteSession], query: RosterQuery) -> [RosterRow] { Roster.sections(sessions, query: query).first?.rows ?? [] }
@Suite("Roster, session.list, session.titles & inherited running") struct RosterTests {
  private let alpha = "/Users/zcl/code/alpha", beta = "/Users/zcl/code/beta"
  @Test func deletedWorkspaceIsNotRebuiltFromTheSessionLog() {
    let sessions = [
      makeSession("empty", cwd: beta, blank: true),
      makeSession("current", cwd: alpha + "/", blank: true),
      makeSession("windows", cwd: "C:\\Work\\Active", blank: true),
      makeSession("named", cwd: beta, blank: true),
      makeSession("running", running: true, cwd: beta, blank: true),
      makeSession("pinned", cwd: beta, blank: true),
      makeSession("pending", cwd: beta, blank: true),
      makeSession("history", cwd: beta, blank: false),
      makeSession("legacy", cwd: beta),
      makeSession("parent", cwd: beta, blank: true),
      makeSession("fork", cwd: beta, parent: "parent", blank: true),
    ]
    let registry = WorkspaceList(
      workspaces: [Workspace(id: "a", path: alpha), Workspace(id: "b", path: "c:/work/active/")],
      pinnedSessionIDs: ["pinned"])
    let names = ["named": "Keep me"]
    let visible = Roster.displaySessions(sessions, workspaces: registry, names: names, waiting: ["pending"])
    #expect(visible.map(\.id) == sessions.dropFirst().map(\.id))
    #expect(visible.compactMap(\.cwd) == [alpha + "/", "C:\\Work\\Active"])
    let sections = Roster.sections(visible, query: RosterQuery(grouping: .workspaceTree, names: names))
    #expect(!sections.contains { $0.header == .workspace("beta") })
    #expect(sections.flatMap(\.rows).first { $0.id == "named" }?.label == "Keep me")
    #expect(sessions.first { $0.id == "history" }?.cwd == beta)
  }
  @Test func unavailableAndEmptyWorkspaceListsAreDifferent() {
    let sessions = [makeSession("empty", cwd: beta, blank: true)]
    #expect(Roster.displaySessions(sessions, workspaces: nil, names: [:]) == sessions)
    #expect(Roster.displaySessions(sessions, workspaces: WorkspaceList(), names: [:]).isEmpty)
  }
  @Test func onlySubagentEdgesCascadeAndRunningCountsDoNotDoubleCount() {
    let all = [
      makeSession("root"), makeSession("child", parent: "root", origin: "subagent"),
      makeSession("nested", running: true, parent: "child", origin: "subagent"),
      makeSession("fork", parent: "root"), makeSession("fork-child", parent: "fork", origin: "subagent"),
      makeSession("old", parent: "root", origin: "subagent", archived: true),
    ]
    #expect(Roster.subagentDescendants(all, of: "root") == ["child", "nested"])
    let cycle = [makeSession("a", parent: "b", origin: "subagent"), makeSession("b", parent: "a", origin: "subagent")]
    #expect(Roster.subagentDescendants(cycle, of: "a") == ["b"])
    let summary = HostAggregateSummary.build(hostID: "h", isLive: true, linkWord: "live", sessions: all, approvals: [], questions: [])
    #expect(summary.sessions.filter(\.running).map(\.sessionID) == ["root"])
  }

  @Test func sessionListAndTitlesCodecs() {
    let full = RemoteSession.list(from: listPayload([["id": .string("a"), "title": .string(""), "updatedAt": .int(1_700_000_000_000), "agentRunning": .bool(true), "cwd": .string(alpha), "parentSessionId": .string("parent-1"), "origin": .string("subagent"), "blank": .bool(true), "archived": .bool(true)]]))
    #expect((full.count, full[0].workspacePath, full[0].parentID, full[0].origin, full[0].blank, full[0].archived) == (1, alpha, "parent-1", "subagent", true, true))
    #expect(full[0].isSubagent)
    let legacy = RemoteSession.list(from: listPayload([["id": .string("a"), "title": .string(""), "updatedAt": .int(7), "agentRunning": .bool(false)]]))[0]
    #expect((legacy.cwd, legacy.parentSessionId, legacy.origin, legacy.blank, legacy.archived, legacy.isSubagent) == (nil, nil, nil, nil, nil, false))
    let falses = RemoteSession.list(from: listPayload([["id": .string("a"), "updatedAt": .int(1), "blank": .bool(false), "archived": .bool(false)]]))[0]
    #expect((falses.blank, falses.archived) == (false, false))
    #expect((makeSession("a", origin: "subagent").isSubagent, makeSession("a", parent: "p").isSubagent, makeSession("a", origin: "worker").isSubagent, makeSession("a").isSubagent) == (true, false, false, false))
    let emp = makeSession("a", cwd: "", parent: "")
    #expect((emp.workspacePath, emp.parentID, emp.isSubagent, makeSession("a", cwd: "   ").workspacePath) == (nil, nil, false, nil))
    for bad in [listPayload([["title": .string("x")]]), listPayload([["id": .string("")]]), .object([:]), .null, .object(["sessions": .string("nope")])] { #expect(RemoteSession.list(from: bad).isEmpty) }
    #expect((SessionTitles.request(ids: ["a", "b"]), SessionTitles.request(ids: [])) == (.object(["ids": .array([.string("a"), .string("b")])]), .object(["ids": .array([])])))
    let pt = SessionTitles.parse(.object(["titles": .object(["a": .string("Fix the roster"), "b": .string("")])]))
    #expect((pt["a"], pt["b"], pt["c"], SessionTitles.parse(.object(["titles": .object(["a": .int(3)])]))["a"]) == ("Fix the roster", "", nil, ""))
    for bad in [JSONValue.object([:]), .null, .object(["titles": .array([])])] { #expect(SessionTitles.parse(bad).isEmpty) }
    let disp = ["a", "b", "c", "d", "e"]
    #expect((SessionTitles.nextBatch(disp, requested: ["a", "b"], startingAt: 2), SessionTitles.nextBatch(disp, requested: Set(disp), startingAt: 2), SessionTitles.nextBatch(disp, requested: [], startingAt: 5), SessionTitles.nextBatch(disp, requested: [], startingAt: -1), SessionTitles.nextBatch(disp, requested: [], startingAt: 2, limit: 2), SessionTitles.nextBatch(disp, requested: [], startingAt: 0, limit: 0)) == (["c", "d", "e"], [], [], [], ["c", "d"], []))
    #expect((SessionTitles.nextBatch((0..<250).map { "s\($0)" }, requested: [], startingAt: 0, limit: 500).count, SessionTitles.maximumBatch, SessionTitles.nextBatch(["a", "b", "a"], requested: [], startingAt: 0)) == (100, 100, ["a", "b"]))
    #expect((SessionTitles.frontier(["a", "b", "c"], requested: ["a", "b"]), SessionTitles.frontier(["a", "b", "c"], requested: ["b"]), SessionTitles.frontier(["a", "b", "c"], requested: ["a", "b", "c"]), SessionTitles.frontier([], requested: [])) == (2, 0, 3, 0))
  }
  @Test func sectionsNamingGroupingTreeOrderAndFilters() {
    let s1 = Roster.sections([makeSession("old", updated: 10), makeSession("new", updated: 20)], query: RosterQuery())
    #expect((s1.map(\.header), s1.first?.rows.map(\.id) ?? [], s1.first?.rows.map(\.depth) ?? [], Roster.sections([], query: RosterQuery()).isEmpty) == ([.none], ["new", "old"], [0, 0], true))
    #expect(Roster.sections([makeSession("b", updated: 10), makeSession("a", updated: 10)], query: RosterQuery()).map { $0.rows.map(\.id) } == [["a", "b"]])
    let byID = Dictionary(uniqueKeysWithValues: sectionRows([makeSession("a"), makeSession("b"), makeSession("c")], query: RosterQuery(names: ["a": "Fix the roster", "b": ""])).map { ($0.id, $0) })
    #expect((byID["a"]?.label, byID["a"]?.hasName, byID["b"]?.label, byID["b"]?.hasName, byID["c"]?.label, byID["c"]?.hasName) == ("Fix the roster", true, SessionHeader.untitled, false, SessionHeader.untitled, false))
    let cached = makeSession("a", title: "From the roster", cwd: "/Users/zcl/remote/local1"), bare = makeSession("b", cwd: "/Users/zcl/remote/local1"), blank = makeSession("a", title: "   ", cwd: "/Users/zcl/remote/local1")
    #expect((Roster.label(for: cached, names: ["a": "From the cache"]), Roster.label(for: cached, names: [:]), Roster.label(for: bare, names: [:]), Roster.label(for: makeSession("c"), names: [:]), Roster.label(for: cached, names: ["a": ""]), Roster.hasName(cached, names: ["a": ""])) == ("From the cache", "From the roster", "local1", SessionHeader.untitled, "From the roster", true))
    #expect((Roster.label(for: blank, names: [:]), Roster.hasName(blank, names: [:]), Roster.label(for: makeSession("b", title: "\n\t"), names: [:]), Roster.hasName(bare, names: [:]), Roster.hasName(makeSession("b"), names: ["b": "From the cache"]), sectionRows([makeSession("0123456789abcdef")], query: RosterQuery()).first?.label) == ("local1", false, SessionHeader.untitled, false, true, SessionHeader.untitled))
    let ws1 = Roster.sections([makeSession("a", updated: 30, cwd: alpha), makeSession("b", updated: 20, cwd: beta), makeSession("c", updated: 10, cwd: alpha)], query: RosterQuery(grouping: .workspace))
    let ws2 = Roster.sections([makeSession("a", updated: 30, cwd: alpha), makeSession("b", updated: 20), makeSession("c", updated: 10)], query: RosterQuery(grouping: .workspace))
    let ws3 = Roster.sections([makeSession("a", updated: 20, cwd: "/x/alpha"), makeSession("b", updated: 10, cwd: "/y/alpha")], query: RosterQuery(grouping: .workspace))
    let ws4 = Roster.sections([makeSession("a", updated: 20, cwd: "/x/alpha"), makeSession("b", updated: 10, cwd: "/y/beta")], query: RosterQuery(grouping: .workspace))
    #expect((ws1.map(\.header), ws1.map { $0.rows.map(\.id) }, ws2.map(\.header), ws2.map { $0.rows.map(\.id) }) == ([.workspace("alpha"), .workspace("beta")], [["a", "c"], ["b"]], [.workspace("alpha"), .unlabeledWorkspace], [["a"], ["b", "c"]]))
    #expect((ws3.map(\.header.title), Set(ws3.map(\.id)).count, ws4.map(\.header.title)) == (["x/alpha", "y/alpha"], 2, ["alpha", "beta"]))
    #expect(["/Users/zcl/code/iphone_remote_use_dsh", "/Users/zcl/code/iphone_remote_use_dsh/", "/", "relative-dir", "", "   ", nil].map(Roster.workspaceShortName) == ["iphone_remote_use_dsh", "iphone_remote_use_dsh", "/", "relative-dir", nil, nil, nil])
    let tree = sectionRows([makeSession("root", updated: 30, cwd: alpha), makeSession("child", updated: 20, cwd: alpha, parent: "root"), makeSession("grandchild", updated: 10, cwd: alpha, parent: "child")], query: RosterQuery(grouping: .workspaceTree))
    let sibs = sectionRows([makeSession("root", updated: 30, cwd: alpha), makeSession("younger", updated: 5, cwd: alpha, parent: "root"), makeSession("older", updated: 20, cwd: alpha, parent: "root")], query: RosterQuery(grouping: .workspaceTree))
    let orph = sectionRows([makeSession("a", updated: 20, cwd: alpha), makeSession("orphan", updated: 10, cwd: alpha, parent: "elsewhere")], query: RosterQuery(grouping: .workspaceTree))
    let cyc = sectionRows([makeSession("a", updated: 20, cwd: alpha, parent: "b"), makeSession("b", updated: 10, cwd: alpha, parent: "a")], query: RosterQuery(grouping: .workspaceTree))
    var chain = [makeSession("s0", updated: 70, cwd: alpha)]; for i in 1..<8 { chain.append(makeSession("s\(i)", updated: Double(70 - i * 10), cwd: alpha, parent: "s\(i - 1)")) }
    let deep = sectionRows(chain, query: RosterQuery(grouping: .workspaceTree))
    #expect((tree.map(\.id), tree.map(\.depth), sibs.map(\.id), orph.map(\.depth), Set(cyc.map(\.id)), deep.map(\.depth)) == (["root", "child", "grandchild"], [0, 1, 2], ["root", "older", "younger"], [0, 0], ["a", "b"], [0, 1, 2, 3, 4, 4, 4, 4]))
    let abc = [makeSession("a", updated: 30), makeSession("b", updated: 20), makeSession("c", updated: 10)]
    #expect((sectionRows(abc, query: RosterQuery(ordering: .manual, manualOrder: ["c"])).map(\.id), sectionRows(Array(abc.prefix(2)), query: RosterQuery(ordering: .manual, manualOrder: ["b", "a", "b"])).map(\.id)) == (["c", "a", "b"], ["b", "a"]))
    #expect(sectionRows([makeSession("blank", updated: 30, blank: true), makeSession("counted", updated: 20, blank: false), makeSession("old-host", updated: 10)], query: RosterQuery(filters: .init(hideBlank: true))).map(\.id) == ["counted", "old-host"])
    #expect(sectionRows([makeSession("origin", updated: 40, origin: "subagent"), makeSession("child", updated: 30, parent: "parent"), makeSession("worker", updated: 20, origin: "worker"), makeSession("plain", updated: 10)], query: RosterQuery(filters: .init(hideSubagent: true))).map(\.id) == ["child", "worker", "plain"])
    let archS = [makeSession("archived", updated: 30, archived: true), makeSession("live", updated: 20, archived: false), makeSession("old", updated: 10)]
    for hb in [false, true] { for hs in [false, true] { for g in RosterGrouping.allCases { let d = Roster.sections(archS, query: .init(filters: .init(hideBlank: hb, hideSubagent: hs), grouping: g)).flatMap(\.rows).map(\.id); #expect(!d.contains("archived") && d.contains("live")) } } }
    #expect(sectionRows([makeSession("br", updated: 40, running: true, blank: true), makeSession("r", updated: 30, running: true), makeSession("i", updated: 20)], query: .init(runningOnly: true, filters: .init(hideBlank: true))).map(\.id) == ["r"])
    #expect(Roster.sections([makeSession("b", updated: 30, cwd: alpha, blank: true), makeSession("k", updated: 20, cwd: alpha)], query: .init(filters: .init(hideBlank: true), grouping: .workspace)).map { $0.rows.map(\.id) } == [["k"]])
    let sList = [makeSession("session-1", updated: 30, cwd: "/Users/zcl/code/roster-work"), makeSession("session-2", updated: 20)], sNames = ["session-2": "Fix the roster"]
    #expect((sectionRows(sList, query: .init(needle: "session-1", names: sNames)).count, sectionRows(sList, query: .init(needle: "FIX THE ROSTER", names: sNames)).map(\.id), sectionRows(sList, query: .init(needle: "roster-work", names: sNames)).map(\.id), sectionRows(sList, query: .init(needle: "  ", names: sNames)).count, Roster.sections([makeSession("a")], query: .init(needle: "zzz")).isEmpty) == (1, ["session-2"], ["session-1"], 2, true))
    #expect((Roster.moved(["a", "b", "c", "d"], fromOffsets: [1], toOffset: 3), Roster.moved(["a", "b", "c", "d"], fromOffsets: [0], toOffset: 4), Roster.moved(["a", "b", "c", "d"], fromOffsets: [3], toOffset: 0), Roster.moved(["a", "b", "c"], fromOffsets: [0, 2], toOffset: 1), Roster.moved(["a", "b"], fromOffsets: [], toOffset: 1), Roster.moved(["a", "b"], fromOffsets: [9], toOffset: 1)) == (["a", "c", "b", "d"], ["b", "c", "d", "a"], ["d", "a", "b", "c"], ["a", "c", "b"], ["a", "b"], ["a", "b"]))
    #expect((Roster.spliced(["a", "b", "c", "d"], visible: ["d", "a"]), Roster.spliced(["a", "b", "c", "d"], visible: ["b", "c", "a", "d"]), Roster.spliced(["a", "b"], visible: []), Roster.spliced([], visible: ["a"])) == (["d", "a", "b", "c"], ["b", "c", "a", "d"], ["a", "b"], ["a"]))
    let before = sectionRows(abc, query: .init(ordering: .manual, manualOrder: [])).map(\.id)
    #expect(sectionRows(abc, query: .init(ordering: .manual, manualOrder: Roster.spliced(before, visible: Roster.moved(before, fromOffsets: [2], toOffset: 0)))).map(\.id) == ["c", "a", "b"])
  }

  @Test func subagentsNestUnderParentsWithoutWhaleFallbackOrCountInflation() {
    let cwd = "/Users/zcl/code/whale"
    let all = [
      makeSession("p1", title: "", updated: 40, cwd: cwd),
      makeSession("c1", title: "", updated: 35, cwd: cwd, parent: "p1", origin: "subagent"),
      makeSession("c2", title: "", updated: 30, cwd: cwd, parent: "p1", origin: "subagent"),
      makeSession("p2", title: "Second", updated: 20, cwd: cwd),
      makeSession("c3", title: "Explore", updated: 15, cwd: cwd, parent: "p2", origin: "subagent")
    ]
    for grouping in RosterGrouping.allCases {
      let sections = Roster.sections(all, query: RosterQuery(grouping: grouping))
      let rows = sections.flatMap(\.rows)
      #expect(Roster.topLevelRowCount(sections) == 2)
      #expect(rows.filter { $0.depth == 0 }.map(\.id) == ["p1", "p2"])
      let c1 = rows.first { $0.id == "c1" }
      #expect(c1?.depth == 1 && c1?.isSubagent == true && c1?.hasName == false)
      #expect(c1?.label == SessionHeader.untitledSubagent && c1?.label != "whale")
      let idxP1 = rows.firstIndex { $0.id == "p1" }!
      #expect(rows[idxP1 + 1].id == "c1" || rows[idxP1 + 1].id == "c2")
    }
    #expect(Roster.topLevelSessionCount(all) == 2)
    #expect(Roster.label(for: all[1], names: [:]) == SessionHeader.untitledSubagent)
    let hidden = Roster.sections(all, query: RosterQuery(filters: RosterFilters(hideSubagent: true))).flatMap(\.rows)
    #expect(hidden.map(\.id).sorted() == ["p1", "p2"])
    let orphan = [makeSession("sub", title: "", cwd: cwd, parent: "gone", origin: "subagent")]
    let orphanRow = Roster.sections(orphan, query: RosterQuery()).first?.rows.first
    #expect(orphanRow?.depth == 0 && orphanRow?.label == SessionHeader.untitledSubagent)
  }
  @Test func subagentSearchAndRunningFiltersKeepGroupedDrillDown() {
    let cwd = "/Users/zcl/code/whale"
    let sessions = [
      RemoteSession(id: "p1", title: "Main goal", updatedAt: 40, agentRunning: false, cwd: cwd),
      RemoteSession(id: "c1", title: "Audit parser", updatedAt: 30, agentRunning: true, cwd: cwd, parentSessionId: "p1", origin: "subagent"),
      RemoteSession(id: "c2", title: "Idle helper", updatedAt: 20, agentRunning: false, cwd: cwd, parentSessionId: "p1", origin: "subagent"),
      RemoteSession(id: "other", title: "Audit elsewhere", updatedAt: 10, agentRunning: true, cwd: cwd)
    ]
    let childMatch = Roster.sections(sessions, query: RosterQuery(needle: "Audit parser"))
    let childRows = childMatch.flatMap(\.rows)
    #expect(childRows.map(\.id) == ["p1", "c1"])
    #expect(childRows.map(\.depth) == [0, 1])
    #expect(Roster.topLevelRowCount(childMatch) == 1)
    let parentMatch = Roster.sections(sessions, query: RosterQuery(needle: "Main goal")).flatMap(\.rows)
    #expect(parentMatch.map(\.id) == ["p1", "c1", "c2"])
    #expect(parentMatch.map(\.depth) == [0, 1, 1])
    #expect(Roster.topLevelRowCount([RosterSection(id: "t", header: .none, rows: parentMatch)]) == 1)
    let running = Roster.sections(sessions, query: RosterQuery(runningOnly: true))
    let runningRows = running.flatMap(\.rows)
    #expect(Set(runningRows.map(\.id)) == Set(["p1", "c1", "other"]))
    #expect(runningRows.first { $0.id == "c1" }?.depth == 1)
    #expect(runningRows.first { $0.id == "p1" }?.subagentRunning == true)
    #expect(Roster.topLevelRowCount(running) == 2)
  }

  @Test func inheritedRunningAndLineageTermination() {
    let r1 = sectionRows([makeSession("parent"), makeSession("child", running: true, parent: "parent", origin: "subagent")], query: RosterQuery()), p1 = r1.first { $0.id == "parent" }
    #expect((p1?.agentRunning, p1?.subagentRunning, p1?.isRunning) == (false, true, true))
    let r2 = sectionRows([makeSession("root"), makeSession("mid", parent: "root"), makeSession("leaf", running: true, parent: "mid", origin: "subagent")], query: RosterQuery())
    #expect((r2.filter(\.isRunning).map(\.id).sorted(), r2.first { $0.id == "root" }?.subagentRunning) == (["leaf", "mid", "root"], true))
    let r3 = sectionRows([makeSession("parent"), makeSession("child", parent: "parent", origin: "subagent")], query: RosterQuery())
    let r4 = sectionRows([makeSession("self", running: true)], query: RosterQuery())
    let r5 = sectionRows([makeSession("parent"), makeSession("child", running: true, parent: "parent", origin: "subagent"), makeSession("idle")], query: .init(runningOnly: true))
    let r6 = sectionRows([makeSession("parent"), makeSession("child", running: true, parent: "parent", origin: "subagent")], query: .init(filters: .init(hideSubagent: true)))
    let r7 = sectionRows([makeSession("a", running: true, parent: "b"), makeSession("b", parent: "a")], query: RosterQuery())
    #expect((r3.allSatisfy { !$0.isRunning }, r4.first?.agentRunning, r4.first?.subagentRunning, r5.map(\.id).sorted(), r6.map(\.id), r6.first?.isRunning) == (true, true, false, ["child", "parent"], ["parent"], true))
    #expect((r7.count, r7.allSatisfy(\.isRunning), Roster.runningIDs([makeSession("orphan", running: true, parent: "gone")]), Roster.runningIDs([makeSession("idle")]).isEmpty) == (2, true, ["orphan"], true))
  }
}
