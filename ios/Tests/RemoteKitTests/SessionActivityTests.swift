import CoreGraphics
import Foundation
import Testing
@testable import RemoteKit
private let saNow = Date(timeIntervalSince1970: 1_760_000_000), saReadAt = Date(timeIntervalSince1970: 1_760_000_120)
private func saSession(_ id: String = "sess-1", title: String? = nil, updatedAt: Double = 0, running: Bool = false, cwd: String? = "/Users/zcl/code/whale", parent: String? = nil, origin: String? = nil, archived: Bool? = nil) -> RemoteSession {
  RemoteSession(id: id, title: title ?? id, updatedAt: updatedAt, agentRunning: running, cwd: cwd, parentSessionId: parent, origin: origin, archived: archived)
}
private func saQuestion(_ sessionID: String = "sess-1", state: String = QuestionRequest.State.open.rawValue, header: String? = "Which branch", body: String = "Which branch should this land on?", options: [String] = ["main", "release/1.0", "hotfix"]) -> QuestionRequest {
  QuestionRequest(sessionID: sessionID, callID: "call-\(sessionID)", state: state, questions: [RemoteQuestion(id: "q-\(sessionID)", question: body, header: header, detail: "detail that must not travel", options: options.map { QuestionOption(label: $0, description: "why " + $0) })])
}
private func saFacts(_ sessions: [RemoteSession], questions: [QuestionRequest] = [], link: LinkState = .live(paired: true), turnEnd: SessionActivityTurnEnd? = nil, names: [String: String] = [:]) -> SessionActivityFacts {
  SessionActivityFacts(sessions: sessions, questions: questions, link: link, turnEnd: turnEnd, names: names)
}
private func saWireRow(_ name: String, _ phase: SessionActivityState.Phase = .running, status: String = "Running") -> SessionActivityRow { SessionActivityRow(name: name, status: status, phase: phase) }
private func saState(phase: SessionActivityState.Phase = .running, line: String = "Running a command", header: String? = nil, options: [String] = [], runningCount: Int = 1, rows: [SessionActivityRow] = []) -> SessionActivityState {
  SessionActivityState(phase: phase, statusLine: line, questionHeader: header, optionLabels: options, asOf: saReadAt, runningCount: runningCount, rows: rows)
}
private func saDecode(_ json: String) throws -> SessionActivityState { try JSONDecoder().decode(SessionActivityState.self, from: Data(json.utf8)) }
@Suite("session activity") struct SessionActivityTests {
  private func card(_ id: String, session: String, token: String? = "tok", state: SessionActivity.SessionActivityCardState = .active) -> SessionActivity.SessionActivityCard { .init(activityId: id, sessionID: session, token: token, state: state) }
  @Test func phaseDerivationAttributesAndPrivacy() throws {
    let run = SessionActivity.state(for: "sess-1", from: saFacts([saSession(running: true)]), asOf: saNow)
    #expect((run.phase, run.statusLine, run.isLiveClaim, run.asOf, run.questionHeader, run.optionLabels.isEmpty) == (.running, "Running", true, saNow, nil, true))
    let anc = SessionActivity.state(for: "sess-1", from: saFacts([saSession("sess-1"), saSession("sess-2", title: "child", running: true, parent: "sess-1")]), asOf: saNow)
    #expect(anc.phase == .running)
    let wait = SessionActivity.state(for: "sess-1", from: saFacts([saSession(running: true)], questions: [saQuestion()]), asOf: saNow)
    #expect((wait.phase, wait.statusLine, wait.isLiveClaim, wait.questionHeader, wait.optionLabels) == (.waitingForAnswer, "Waiting for your answer", true, "Which branch", ["main", "release/1.0"]))
    let bytes = String(decoding: try JSONEncoder().encode(wait), as: UTF8.self)
    #expect((!bytes.contains("Which branch should this land on?"), !bytes.contains("detail that must not travel"), !bytes.contains("why main"), bytes.contains("Waiting for your answer"), bytes.contains("Which branch"), bytes.contains("main")) == (true, true, true, true, true, true))
    let fail = SessionActivity.state(for: "sess-1", from: saFacts([saSession()], turnEnd: .stopped("interrupted")), asOf: saNow)
    let ended = SessionActivity.state(for: "sess-gone", from: saFacts([saSession(running: true)]), asOf: saNow)
    let done = SessionActivity.state(for: "sess-1", from: saFacts([saSession()], turnEnd: .completed), asOf: saNow)
    #expect((fail.phase, fail.statusLine, fail.isLiveClaim, ended.phase, ended.statusLine, ended.isLiveClaim) == (.failed, "Stopped: interrupted", false, .ended, "Session closed", false))
    #expect((done.phase, done.statusLine, SessionActivity.freshWindow, SessionActivity.optionLabelLimit) == (.ended, "Turn finished", 90, 2))
    let cont = SessionActivity.state(for: "sess-1", from: saFacts([saSession(running: true)], questions: [saQuestion(state: QuestionRequest.State.continued.rawValue)]), asOf: saNow)
    #expect((cont.phase, cont.questionHeader, cont.optionLabels.isEmpty) == (.running, nil, true))
    for link in [LinkState.idle, .connecting, .retrying(attempt: 3, delaySeconds: 2, reason: "socket died"), .failed("no route"), .closed, .live(paired: false)] {
      #expect(SessionActivity.state(for: "sess-1", from: saFacts([saSession(running: true)], link: link), asOf: saNow).phase == .running)
    }
    let unp = SessionActivity.state(for: "sess-1", from: saFacts([saSession()], questions: [saQuestion()], link: .live(paired: false)), asOf: saNow)
    #expect((unp.phase, unp.statusLine, unp.optionLabels.isEmpty, unp.questionHeader) == (.waitingForAnswer, "Waiting — not paired", true, "Which branch"))
    #expect(SessionActivity.state(for: "sess-1", from: saFacts([saSession(running: true)], questions: [saQuestion("sess-2")]), asOf: saNow).phase == .running)
    let named = SessionActivity.attributes(for: saSession(title: "host title", cwd: "/Users/zcl/code/whale/"), names: ["sess-1": "my rename"], startedAt: saNow)
    let unnamed = SessionActivity.attributes(for: saSession(title: "", cwd: nil), startedAt: saNow)
    #expect((named.sessionID, named.sessionName, named.workspaceShort, named.startedAt, unnamed.sessionName, unnamed.workspaceShort) == ("sess-1", "my rename", "whale", saNow, SessionHeader.untitled, nil))
    let longA = SessionActivity.attributes(for: saSession(title: "host title that is much too long"), startedAt: saNow)
    #expect((longA.sessionName, longA.displayName, SessionActivityAttributes.compactName(longA.displayName)) == ("host title that is much too long", "host title that is m…", "host t…"))
  }
  @Test(arguments: [
    ("whale", "whale"), ("abcdef", "abcdef"), ("abcdefg", "abcdef…"), ("Fix the flaky test", "Fix th…"),
    ("修复不稳定的测试", "修复不稳定的…"), ("🐋🐋🐋🐋🐋🐋🐋", "🐋🐋🐋🐋🐋🐋…"),
    ("e\u{301}e\u{301}e\u{301}e\u{301}e\u{301}e\u{301}", "e\u{301}e\u{301}e\u{301}e\u{301}e\u{301}e\u{301}"),
    (String(repeating: "👩‍👩‍👧‍👦", count: 6), String(repeating: "👩‍👩‍👧‍👦", count: 6)),
    (String(repeating: "👩‍👩‍👧‍👦", count: 7), String(repeating: "👩‍👩‍👧‍👦", count: 6) + "…"),
    ("", nil), ("   ", nil), (" \n\t ", nil), ("  whale  ", "whale"),
  ] as [(String, String?)])
  func compactNameRules(input: String, expected: String?) {
    #expect(SessionActivityAttributes.compactName(input) == expected)
    #expect(SessionActivityAttributes.compactName("a very long session name indeed")?.count == SessionActivityAttributes.compactNameLimit + 1)
  }
  @Test func selectionCapacityCardsTurnReadAndClaims() {
    let r = [saSession("freshest", updatedAt: 400, running: true), saSession("fresher", updatedAt: 300, running: true), saSession("waiting", updatedAt: 100, running: true), saSession("quiet", updatedAt: 0, running: true)]
    let f = saFacts(r, questions: [saQuestion("waiting")])
    #expect((SessionActivity.selection(from: f), SessionActivity.cardCapacity, SessionActivity.starting(from: f, existing: [])) == (["waiting", "freshest", "fresher", "quiet"], 1, ["waiting"]))
    #expect(SessionActivity.selection(from: saFacts([saSession("b", updatedAt: 900, running: true), saSession("a", updatedAt: 800, running: true)], questions: [saQuestion("a"), saQuestion("b")])) == ["a", "b"])
    #expect(SessionActivity.selection(from: saFacts([saSession("busy", updatedAt: 100, running: true), saSession("continued", updatedAt: 900, running: true)], questions: [saQuestion("continued", state: QuestionRequest.State.continued.rawValue)])) == ["continued", "busy"])
    #expect(SessionActivity.selection(from: saFacts([saSession("busy", updatedAt: 1, running: true)], questions: [saQuestion("gone")])) == ["busy"])
    let five = saFacts((1...5).reversed().map { saSession("s\($0)", updatedAt: Double($0 * 100), running: true) })
    #expect((SessionActivity.starting(from: five, existing: ["s1"]).isEmpty, SessionActivity.starting(from: five, existing: ["s1"], capacity: 1).isEmpty, SessionActivity.selection(from: five), SessionActivity.starting(from: five, existing: []), SessionActivity.starting(from: five, existing: ["s5"]).isEmpty) == (true, true, ["s5", "s4", "s3", "s2", "s1"], ["s5"], true))
    #expect(SessionActivity.starting(from: five, existing: SessionActivity.cardedSessions([card("A", session: "s5", state: .dismissed)])) == ["s5"])
    let toks = SessionActivity.tokensToRegister([card("A", session: "s1", token: "ta"), card("B", session: "s2", token: "tb", state: .dismissed), card("C", session: "s3", token: "tc", state: .ended), card("D", session: "s4", token: "td", state: .stale), card("E", session: "s5", token: nil)])
    #expect((toks.map(\.activityId), toks.map(\.sessionID)) == (["A", "D"], ["s1", "s4"]))
    let busyF = saFacts([saSession("busy", updatedAt: 10, running: true)])
    #expect((SessionActivity.cardedSessions([card("A", session: "busy", state: .dismissed)]).isEmpty, SessionActivity.starting(from: busyF, existing: []), SessionActivity.cardedSessions([card("A", session: "busy")]), SessionActivity.cardedSessions([card("A", session: "busy", state: .stale)])) == (true, ["busy"], ["busy"], ["busy"]))
    let idleR = [saSession("open", updatedAt: 10)]
    #expect((SessionActivity.rosterNeededForTurn(turnRunning: true, selectedSessionID: "open", sessions: idleR, cardedSessions: []), SessionActivity.rosterNeededForTurn(turnRunning: true, selectedSessionID: "open", sessions: [saSession("open", updatedAt: 10, running: true)], cardedSessions: []), SessionActivity.rosterNeededForTurn(turnRunning: true, selectedSessionID: "open", sessions: idleR, cardedSessions: ["open"]), SessionActivity.rosterNeededForTurn(turnRunning: true, selectedSessionID: nil, sessions: idleR, cardedSessions: [])) == (true, false, false, false))
    let runR = [saSession("carded", updatedAt: 10, running: true), saSession("other", updatedAt: 5, running: true)]
    #expect((SessionActivity.rosterNeededForTurn(turnRunning: false, selectedSessionID: "carded", sessions: runR, cardedSessions: ["carded"]), SessionActivity.rosterNeededForTurn(turnRunning: false, selectedSessionID: "quiet", sessions: runR, cardedSessions: ["quiet", "carded"]), SessionActivity.rosterNeededForTurn(turnRunning: false, selectedSessionID: "other", sessions: runR, cardedSessions: ["gone"]), SessionActivity.rosterNeededForTurn(turnRunning: false, selectedSessionID: "carded", sessions: [saSession("carded", updatedAt: 10)], cardedSessions: ["carded"])) == (true, false, false, false))
    let pair = [saSession("a", updatedAt: 2, running: true), saSession("b", updatedAt: 1, running: true)]
    #expect((Roster.runningIDs(pair).count, SessionActivity.state(for: "a", from: saFacts(pair), asOf: saNow).runningCount, SessionActivity.state(for: "b", from: saFacts(pair), asOf: saNow).runningCount, SessionActivity.state(for: "a", from: saFacts([pair[0]]), asOf: saNow).runningCount, SessionActivityState(phase: .running, statusLine: "Running", asOf: saNow, runningCount: 0).runningCount) == (2, 2, 2, 1, 1))
    let s1 = SessionActivityState(phase: .running, statusLine: "Running", asOf: saNow, runningCount: 1), sLater = SessionActivityState(phase: .running, statusLine: "Running", asOf: saNow.addingTimeInterval(30), runningCount: 1), s2 = SessionActivityState(phase: .running, statusLine: "Running", asOf: saNow, runningCount: 2)
    #expect((s1 != sLater, s1.saysTheSame(as: sLater), s1.saysTheSame(as: s2), SessionActivity.tapOpensTheRunningList(1), SessionActivity.tapOpensTheRunningList(2), SessionActivity.tapOpensTheRunningList(9)) == (true, true, false, false, true, true))
  }
  @Test func codecLenienceAndWireRows() throws {
    let attrs = SessionActivity.attributes(for: saSession(title: "Fix the flaky test"), startedAt: saNow)
    let older = try saDecode(#"{"phase":"running","statusLine":"Running","asOf":771692800.0}"#)
    #expect((older.runningCount, older.phase, older.statusLine, older.optionLabels.isEmpty, older.questionHeader, older.rows.isEmpty) == (1, .running, "Running", true, nil, true))
    #expect((try saDecode(#"{"phase":"waitingForAnswer","statusLine":"Waiting for your answer","asOf":771692800.0,"runningCount":0}"#).runningCount, try saDecode(#"{"phase":"running","statusLine":"Running","asOf":771692800.0,"runningCount":-3}"#).runningCount, try saDecode(#"{"phase":"running","statusLine":"Running","asOf":771692800.0,"runningCount":4}"#).runningCount) == (1, 1, 4))
    #expect(abs(try saDecode(#"{"phase":"running","statusLine":"Running","asOf":1750000000.0}"#).asOf.timeIntervalSinceReferenceDate - 771_692_800.0) < 0.5)
    #expect(abs(try saDecode(#"{"phase":"running","statusLine":"Running","asOf":"2025-06-15T15:06:40Z"}"#).asOf.timeIntervalSinceReferenceDate - 771_692_800.0) < 0.5)
    #expect(abs(try saDecode(#"{"phase":"running","statusLine":"Running","asOf":"2025-06-15T15:06:40.500Z"}"#).asOf.timeIntervalSinceReferenceDate - 771_692_800.5) < 0.5)
    #expect(try saDecode(#"{"phase":"running","statusLine":"Running","asOf":{"broken":true}}"#).asOf.timeIntervalSinceReferenceDate == 0)
    let noLine = try saDecode(#"{"phase":"waitingForAnswer","asOf":771692800.0}"#)
    #expect((noLine.statusLine.isEmpty, noLine.claimLine, try saDecode(#"{"phase":"running","statusLine":17,"asOf":771692800.0}"#).claimLine) == (true, "Waiting for your answer", "Running"))
    #expect(throws: (any Error).self) { try saDecode(#"{"phase":"thinking","statusLine":"Running","asOf":771692800.0}"#) }
    let enc = SessionActivityState(phase: .waitingForAnswer, statusLine: "Waiting for your answer", questionHeader: "Which branch", optionLabels: ["main"], asOf: saNow, runningCount: 3, rows: [saWireRow("alpha")])
    let v = try JSONDecoder().decode(JSONValue.self, from: try JSONEncoder().encode(enc)), row = try #require(v["rows"]?.arrayValue?.first)
    #expect((v["runningCount"]?.intValue, v["phase"]?.stringValue, v["statusLine"]?.stringValue, v["questionHeader"]?.stringValue, v["optionLabels"]?.arrayValue?.first?.stringValue, v["asOf"]?.doubleValue) == (3, "waitingForAnswer", "Waiting for your answer", "Which branch", "main", saNow.timeIntervalSinceReferenceDate))
    #expect((row["name"]?.stringValue, row["status"]?.stringValue, row["phase"]?.stringValue, row.objectValue?.keys.sorted()) == ("alpha", "Running", "running", ["name", "phase", "status"]))
    let badRows = try saDecode(#"{"phase":"running","statusLine":"Running","asOf":771692800.0,"rows":"nope"}"#)
    #expect((try saDecode(#"{"phase":"running","statusLine":"Running","asOf":771692800.0,"rows":[]}"#).rows.isEmpty, badRows.rows.isEmpty, badRows.cardRows(attributes: attrs).count) == (true, true, 1))
    let mixed = try saDecode(#"{"phase":"running","statusLine":"Running","asOf":771692800.0,"rows":[{"name":"alpha","status":"Running","phase":"running"},{"name":"beta","status":"Thinking","phase":"thinking"},{"name":"gamma","status":"Running","phase":"waitingForAnswer"},{"name":"   ","status":"Running","phase":"running"},{"name":"delta","phase":"running"}]}"#)
    #expect((mixed.rows.map(\.name), mixed.rows.map(\.phase), mixed.cardRows(attributes: attrs).map(\.name)) == (["alpha", "gamma"], [.running, .waitingForAnswer], ["alpha", "gamma"]))
    let foreign = try saDecode(#"{"phase":"running","statusLine":"Running","asOf":771692800.0,"rows":[{"name":"alpha","status":"正在执行","phase":"running"},{"name":"beta","status":"有待回答的问题","phase":"waitingForAnswer"},{"name":"gamma","status":"","phase":"running"},{"name":"delta","status":"Running","phase":"running"}]}"#)
    #expect((foreign.rows.first?.status, foreign.cardRows(attributes: attrs).map(\.status), SessionActivityState.phraseTable, SessionActivityState(phase: .running, statusLine: "正在执行", asOf: saNow).cardRows(attributes: attrs).first?.status) == ("正在执行", ["Running", "Waiting for your answer", "Running"], ["Running", "Waiting for your answer", "Stopped", "Turn finished"], "正在执行"))
    #expect((SessionActivityState.phrase(for: .running), SessionActivityState.phrase(for: .waitingForAnswer), SessionActivityState.phrase(for: .failed), SessionActivityState.phrase(for: .ended)) == ("Running", "Waiting for your answer", "Stopped", "Turn finished"))
    let cut = try saDecode(#"{"phase":"running","statusLine":"Running","asOf":771692800.0,"rows":[{"name":"r1","status":"Running","phase":"running"},{"name":"r2","status":"Running","phase":"running"},{"name":"r3","status":"Running","phase":"running"},{"name":"r4","status":"Running","phase":"running"},{"name":"r5","status":"Running","phase":"running"}]}"#)
    let built = SessionActivityState(phase: .running, statusLine: "Running", asOf: saNow, rows: (1...5).map { saWireRow("r\($0)") })
    #expect((SessionActivity.rowLimit, cut.rows.map(\.name), built.rows.map(\.name), built.cardRows(attributes: attrs).map(\.name)) == (3, ["r1", "r2", "r3"], ["r1", "r2", "r3"], ["r1", "r2", "r3"]))
    let r1 = saState(rows: [saWireRow("alpha")]), rSame = SessionActivityState(phase: .running, statusLine: "Running a command", asOf: saReadAt.addingTimeInterval(30), rows: [saWireRow("alpha")])
    #expect((r1.saysTheSame(as: rSame), r1.saysTheSame(as: saState(rows: [saWireRow("alpha", .waitingForAnswer, status: "Waiting")])), r1.saysTheSame(as: saState(rows: [saWireRow("alpha"), saWireRow("beta")]))) == (true, false, false))
  }
}
@Suite("session activity lock card & card rows") struct SessionActivityLockAndRowsTests {
  private func attrs(_ name: String = "Fix the flaky test", workspace: String? = "whale") -> SessionActivityAttributes { .init(sessionID: "sess-1", sessionName: name, workspaceShort: workspace, startedAt: saNow) }
  private func lock(_ state: SessionActivityState = saState(), attributes: SessionActivityAttributes? = nil, stale: Bool = false) -> SessionActivityLockFacts { .init(attributes: attributes ?? attrs(), state: state, isStale: stale) }
  @Test func lockCornerBrandRowsStaleAndQuestions() {
    let lone = lock(), several = lock(saState(runningCount: 2)), old = lock(stale: true)
    #expect((lone.corner, several.corner, old.corner, SessionActivityLockFacts.brandName, lone.brand, old.brand) == (.timer(since: saNow), .count(line: "2 running", emphasised: false), .asOf(saReadAt), "Whale", "Whale", "Whale"))
    let mixed = lock(saState(runningCount: 3, rows: [saWireRow("alpha"), saWireRow("beta", .waitingForAnswer, status: "Waiting for your answer"), saWireRow("gamma")]))
    let floor = lock(saState(phase: .waitingForAnswer, line: "Waiting for your answer", runningCount: 2, rows: [saWireRow("alpha"), saWireRow("beta")]))
    #expect((lock(saState(runningCount: 3)).corner, mixed.corner, floor.corner, lock(saState(phase: .waitingForAnswer, runningCount: 1)).corner) == (.count(line: "3 running", emphasised: false), .count(line: "3 running · 1 waiting", emphasised: true), .count(line: "2 running · 1 waiting", emphasised: true), .timer(since: saNow)))
    #expect((lone.rows, lock(saState(line: "   ")).rows.first?.status, lock(saState(phase: .waitingForAnswer, line: "Waiting for your answer")).rows.first?.phase) == ([SessionActivityCardRow(name: "Fix the flaky test", status: "Running a command", phase: .running)], "Running", .waitingForAnswer))
    let clean = lock(saState(runningCount: 2, rows: [saWireRow("你是本仓 (/Users/zcl/code/iphone_remote_use_dsh)"), saWireRow("  Fix the flaky test  ", .waitingForAnswer, status: "  Waiting for your answer  ")]))
    #expect((clean.rows.map(\.name), clean.rows.map(\.status)) == (["你是本仓", "Fix the flaky test"], ["Running", "Waiting for your answer"]))
    let foreign = lock(saState(runningCount: 3, rows: [saWireRow("a", .running, status: "正在执行"), saWireRow("b", .waitingForAnswer, status: "有待回答的问题"), saWireRow("c", .running, status: "   ")]))
    #expect((foreign.rows.map(\.status), lock(saState(line: "正在执行")).rows.first?.status, lock(saState(runningCount: 4, rows: (1...5).map { saWireRow("r\($0)") })).rows.map(\.name)) == (["Running", "Waiting for your answer", "Running"], "正在执行", ["r1", "r2", "r3"]))
    let stale = lock(saState(phase: .waitingForAnswer, line: "Waiting for your answer", header: "Which branch", options: ["main", "release/1.2"], runningCount: 3, rows: [saWireRow("alpha"), saWireRow("beta", .waitingForAnswer, status: "Waiting for your answer")]), stale: true)
    #expect((stale.rows.map(\.name), stale.rows.map(\.status), stale.corner, stale.rows.allSatisfy { $0.questionHeader == nil && $0.optionLabels.isEmpty }, old.rows.map(\.name), old.rows.map(\.status)) == (["alpha", "beta"], ["", ""], .asOf(saReadAt), true, ["Fix the flaky test"], [""]))
    for raw in ["", "   ", "(/Users/zcl/code/whale)", "你是本仓 (/Users/zcl/code/iphone_remote_use_dsh)", String(repeating: "修", count: 30)] {
      let a = attrs(raw), name = lock(attributes: a).rows.first?.name ?? ""
      #expect((!name.isEmpty, name == a.displayName, !name.contains("/"), !name.contains("·")) == (true, true, true, true))
      if raw.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("(") { #expect(name == "whale") }
    }
    for p in [SessionActivityState.Phase.running, .waitingForAnswer, .failed, .ended] {
      let c1 = lock(saState(phase: p, line: "  ")), c2 = lock(saState(phase: p, line: "Running", runningCount: 2))
      #expect((!(c1.rows.first?.status.isEmpty ?? true), c1.corner == .timer(since: saNow)) == (true, true))
      if case .count = c2.corner {} else { Issue.record("two sessions need count") }
    }
    #expect(lock(saState(phase: .ended, line: "Turn finished")).rows.first?.status == "Turn finished")
    let qCard = lock(saState(phase: .waitingForAnswer, line: "Waiting for your answer", header: "Which branch", options: ["main", "release/1.2"], runningCount: 3, rows: [saWireRow("alpha"), saWireRow("beta", .waitingForAnswer, status: "Waiting for your answer"), saWireRow("gamma")]))
    #expect((qCard.rows[1].questionHeader, qCard.rows[1].optionLabels, qCard.rows[0].questionHeader, qCard.rows[2].questionHeader) == ("Which branch", ["main", "release/1.2"], nil, nil))
    let twoW = lock(saState(phase: .waitingForAnswer, header: "Which branch", options: ["main"], runningCount: 2, rows: [saWireRow("a", .waitingForAnswer, status: "Waiting for your answer"), saWireRow("b", .waitingForAnswer, status: "Waiting for your answer")]))
    #expect((twoW.rows[0].questionHeader, twoW.rows[0].optionLabels, twoW.rows[1].questionHeader, twoW.rows[1].optionLabels.isEmpty) == ("Which branch", ["main"], nil, true))
    let synthW = lock(saState(phase: .waitingForAnswer, line: "Waiting for your answer", header: "Which branch", options: ["a", "b", "c"]))
    #expect((synthW.rows.first?.questionHeader, synthW.rows.first?.optionLabels) == ("Which branch", ["a", "b"]))
    let runH = lock(saState(header: "Which branch", options: ["main", "release/1.2"]))
    let mixH = lock(saState(header: "Which branch", options: ["main"], rows: [saWireRow("a", .waitingForAnswer, status: "Waiting for your answer")]))
    #expect((runH.rows.allSatisfy { $0.questionHeader == nil && $0.optionLabels.isEmpty }, mixH.rows.first?.questionHeader == nil, mixH.rows.first?.optionLabels.isEmpty == true) == (true, true, true))
    let ord1 = lock(saState(phase: .waitingForAnswer, header: "Which branch", runningCount: 2, rows: [saWireRow("fresher"), saWireRow("waiting", .waitingForAnswer, status: "Waiting for your answer")]))
    let ord2 = lock(saState(phase: .waitingForAnswer, header: "Which branch", runningCount: 2, rows: [saWireRow("waiting", .waitingForAnswer, status: "Waiting for your answer"), saWireRow("fresher")]))
    #expect((ord1.rows.map(\.name), ord1.rows[1].questionHeader, ord2.rows.map(\.name), ord2.rows[0].questionHeader) == (["fresher", "waiting"], "Which branch", ["waiting", "fresher"], "Which branch"))
  }
  @Test func cardRowSelectionOrderingAndSubagentRules() {
    let roster = [saSession("t1", updatedAt: 300, running: true), saSession("t2", updatedAt: 200, running: true), saSession("t3", updatedAt: 100, running: true), saSession("p1", updatedAt: 50), saSession("p2", updatedAt: 40), saSession("c1", updatedAt: 30, running: true, parent: "p1", origin: RemoteSession.subagentOrigin), saSession("c2", updatedAt: 20, running: true, parent: "p2", origin: RemoteSession.subagentOrigin), saSession("c3", updatedAt: 10, running: true, parent: "t1", origin: RemoteSession.subagentOrigin), saSession("c4", updatedAt: 5, running: true, parent: "t2", origin: RemoteSession.subagentOrigin)]
    let f1 = saFacts(roster), s1 = SessionActivity.state(for: "t1", from: f1, asOf: saNow)
    #expect((f1.run.runningIDs.count, Roster.runningIDs(roster).count, s1.runningCount, s1.rows.map(\.name)) == (9, 9, 5, ["t1", "t2", "t3"]))
    let liveS = SessionActivity.state(for: "open", from: SessionActivityFacts(sessions: [saSession("open", updatedAt: 1)], questions: [], link: .live(paired: true), liveTurnSessionID: "open"), asOf: saNow)
    #expect((liveS.phase, liveS.runningCount, liveS.rows.map(\.name)) == (.running, 1, ["open"]))
    let four = [saSession("a", updatedAt: 3, running: true), saSession("b", updatedAt: 2, running: true), saSession("c", updatedAt: 1, running: true), saSession("d", updatedAt: 0, running: true)]
    let s4 = SessionActivity.state(for: "b", from: saFacts(four), asOf: saNow), cutS = SessionActivity.state(for: "d", from: saFacts(four), asOf: saNow)
    #expect((s4.rows.map(\.name), s4.rows.map(\.status), cutS.rows.map(\.name), cutS.runningCount) == (["a", "b", "c"], ["Running", "Running", "Running"], ["a", "b", "d"], 4))
    let hTitle = "你是本仓 (/Users/zcl/code/iphone_remote_use_dsh)", rNamed = [saSession("s1", title: hTitle, running: true)], aNamed = SessionActivity.attributes(for: rNamed[0], startedAt: saNow)
    let plain = SessionActivity.state(for: "s1", from: saFacts(rNamed), asOf: saNow), renamed = SessionActivity.state(for: "s1", from: saFacts(rNamed, names: ["s1": "my rename"]), asOf: saNow)
    #expect((plain.rows.map(\.name), plain.cardRows(attributes: aNamed).map(\.name), renamed.rows.map(\.name), renamed.cardRows(attributes: aNamed).map(\.name)) == ([hTitle], ["你是本仓"], ["my rename"], ["my rename"]))
    let hidF = saFacts([saSession("a", updatedAt: 5, running: true), saSession("archived", updatedAt: 4, running: true, archived: true), saSession("child", updatedAt: 3, running: true, parent: "a", origin: RemoteSession.subagentOrigin)])
    let hidS = SessionActivity.state(for: "a", from: hidF, asOf: saNow)
    #expect((SessionActivity.cardSessionIDs(from: hidF), hidS.runningCount, hidS.rows.map(\.name)) == (["a"], 1, ["a"]))
    let waitF = saFacts([saSession("fresh", updatedAt: 900, running: true), saSession("both", updatedAt: 800, running: true), saSession("second", updatedAt: 700, running: true), saSession("quiet", updatedAt: 100)], questions: [saQuestion("both"), saQuestion("second")])
    let waitS = SessionActivity.state(for: "fresh", from: waitF, asOf: saNow)
    #expect((SessionActivity.cardSessionIDs(from: waitF), waitS.rows.map(\.name), waitS.rows.map(\.phase), waitS.rows.map(\.status)) == (["both", "second", "fresh"], ["both", "second", "fresh"], [.waitingForAnswer, .waitingForAnswer, .running], ["Waiting for your answer", "Waiting for your answer", "Running"]))
    let contF = saFacts([saSession("moved", updatedAt: 100, running: true), saSession("fresh", updatedAt: 900, running: true)], questions: [saQuestion("moved", state: QuestionRequest.State.continued.rawValue)])
    #expect((SessionActivity.cardSessionIDs(from: contF), SessionActivity.state(for: "moved", from: contF, asOf: saNow).rows.map(\.phase)) == (["fresh", "moved"], [.running, .running]))
    let threeWF = saFacts([saSession("w1", updatedAt: 9, running: true), saSession("w2", updatedAt: 8, running: true), saSession("w3", updatedAt: 7, running: true), saSession("r1", updatedAt: 6, running: true), saSession("r2", updatedAt: 5, running: true)], questions: [saQuestion("w1"), saQuestion("w2"), saQuestion("w3")])
    let threeWS = SessionActivity.state(for: "r1", from: threeWF, asOf: saNow)
    #expect((SessionActivity.cardSessionIDs(from: threeWF), SessionActivity.cardRowIDs(from: threeWF), threeWS.rows.map(\.phase), threeWS.rows.last?.name, threeWS.runningCount) == (["w1", "w2", "w3", "r1", "r2"], ["w1", "w2", "r1"], [.waitingForAnswer, .waitingForAnswer, .running], "r1", 5))
    let twoWF = saFacts([saSession("w1", updatedAt: 9, running: true), saSession("w2", updatedAt: 8, running: true), saSession("r1", updatedAt: 7, running: true), saSession("r2", updatedAt: 6, running: true)], questions: [saQuestion("w1"), saQuestion("w2")])
    #expect((SessionActivity.cardSessionIDs(from: twoWF), SessionActivity.cardRowIDs(from: twoWF)) == (["w1", "w2", "r1", "r2"], ["w1", "w2", "r1"]))
    let subR = [saSession("parent", updatedAt: 900), saSession("child", updatedAt: 800, running: true, parent: "parent", origin: RemoteSession.subagentOrigin)]
    let subF = saFacts(subR, questions: [saQuestion("child", options: ["main"])]), subS = SessionActivity.state(for: "child", from: subF, asOf: saNow), subDrawn = subS.cardRows(attributes: SessionActivity.attributes(for: subR[1], startedAt: saNow))
    #expect((SessionActivity.selection(from: subF), SessionActivity.starting(from: subF, existing: []), SessionActivity.cardSessionIDs(from: subF), subS.phase, subS.rows.map(\.name), subS.rows.map(\.phase)) == (["child", "parent"], ["child"], ["parent"], .waitingForAnswer, ["child", "parent"], [.waitingForAnswer, .running]))
    #expect((subDrawn.map(\.name), subDrawn.first?.questionHeader, subDrawn.first?.optionLabels) == (["child", "parent"], "Which branch", ["main"]))
    let subCutF = saFacts([saSession("t1", updatedAt: 900, running: true), saSession("t2", updatedAt: 800, running: true), saSession("t3", updatedAt: 700, running: true), saSession("child", updatedAt: 600, running: true, parent: "t1", origin: RemoteSession.subagentOrigin)])
    let subCutS = SessionActivity.state(for: "child", from: subCutF, asOf: saNow)
    #expect((SessionActivity.cardSessionIDs(from: subCutF), subCutS.rows.map(\.name), subCutS.runningCount) == (["t1", "t2", "t3"], ["t1", "t2", "child"], 4))
  }
}
@Suite("session activity faces") struct SessionActivityFacesTests {
  @Test func metricsTintAndIslandClaims() throws {
    let m = SessionActivityLockMetrics.self
    let type: Set<CGFloat> = [m.brand, m.count, m.clock, m.rowName, m.rowStatus, m.question]
    #expect((type, m.clock == m.rowName, m.brand == m.rowStatus, m.question == m.rowStatus, m.count < m.brand && m.brand < m.rowName && m.rowName < m.mark) == ([11, 13, 15], true, true, true, true))
    #expect((m.mark, m.markCornerRadius, m.lineSpacing, m.bandSpacing, m.rowSpacing, m.markSpacing) == (18, 5, 2, 6, 8, 6))
    #expect((m.verticalPadding, m.horizontalPadding, m.clockWidth, m.optionSpacing) == (17, 15, 64, 10))
    let t = SessionActivityLockTint.self
    #expect((abs(t.brandRed - 65.0 / 255.0) < 1e-6, abs(t.brandGreen - 118.0 / 255.0) < 1e-6, abs(t.brandBlue - 230.0 / 255.0) < 1e-6, t.lightAlpha, t.darkAlpha) == (true, true, true, 0.08, 0.16))
    let e = SessionActivityIslandMetrics.Expanded.self, c = SessionActivityIslandMetrics.Compact.self
    #expect((Set([e.name, e.status]), e.lineSpacing, e.verticalPadding >= 1 && e.verticalPadding <= 3, e.name < e.badge, e.heightBudget <= 34, e.name + e.status + e.verticalPadding * 2 <= e.heightBudget) == ([11, 13], 0, true, true, true, true))
    #expect((Set([c.name, c.timer, c.count, c.stamp]), c.stamp < c.name && c.name == c.timer && c.timer < c.count && c.name < c.badge, SessionActivityIslandMetrics.Minimal.mark > 0) == ([11, 12, 15], true, true))
    let s = saSession(title: "你是本仓 (/Users/zcl/code/iphone_remote_use_dsh)", cwd: "/Users/zcl/code/iphone_remote_use_dsh"), runS = saSession(title: s.title, running: true, cwd: s.cwd)
    let attrs = SessionActivity.attributes(for: s, startedAt: saNow)
    let states = [SessionActivity.state(for: "sess-1", from: saFacts([runS]), asOf: saNow), SessionActivity.state(for: "sess-1", from: saFacts([runS], questions: [saQuestion()]), asOf: saNow), SessionActivity.state(for: "sess-1", from: saFacts([s], turnEnd: .stopped("rate limited")), asOf: saNow), SessionActivity.state(for: "sess-1", from: saFacts([s]), asOf: saNow)]
    for st in states {
      let lf = SessionActivityLockFacts(attributes: attrs, state: st, isStale: false), isl = SessionActivityIslandFacts(attributes: attrs, state: st, isStale: false)
      #expect((lf.corner == .timer(since: saNow), lf.rows.count, lf.rows.first?.status, lf.rows.first?.name) == (true, 1, st.claimLine, attrs.displayName))
      if case .status(let line, _) = isl.claim { #expect(!line.isEmpty) } else { Issue.record("expected status") }
    }
    func claimText(_ c: SessionActivityClaim) -> String? { if case .status(let s, _) = c { return s }; return nil }
    #expect((claimText(SessionActivityIslandFacts(attributes: attrs, state: states[3], isStale: false).claim), claimText(SessionActivityIslandFacts(attributes: attrs, state: SessionActivity.state(for: "sess-1", from: saFacts([]), asOf: saNow), isStale: false).claim)) == ("Turn finished", "Session closed"))
    #expect((SessionActivityState(phase: .running, statusLine: "  ", asOf: saNow).claimLine, SessionActivityState(phase: .waitingForAnswer, statusLine: "  ", asOf: saNow).claimLine, SessionActivityState(phase: .failed, statusLine: "  ", asOf: saNow).claimLine, SessionActivityState(phase: .ended, statusLine: "  ", asOf: saNow).claimLine, SessionActivityState(phase: .running, statusLine: " Running \n", asOf: saNow).claimLine) == ("Running", "Waiting for your answer", "Stopped", "Turn finished", "Running"))
    let long = SessionActivityDisplayName.display(String(repeating: "修", count: 30))
    #expect((long, SessionActivityAttributes.compactName(long), SessionActivityAttributes.compactName(String(repeating: "修", count: 19) + "…")) == (String(repeating: "修", count: 20) + "…", String(repeating: "修", count: 6) + "…", String(repeating: "修", count: 6) + "…"))
    for raw in ["", "   ", "(/Users/zcl/code/whale)", String(repeating: "修", count: 30)] {
      let name = SessionActivityDisplayName.display(raw, workspaceShort: "whale"), pill = SessionActivityAttributes.compactName(name)
      #expect((!name.isEmpty, pill?.isEmpty == false, (pill?.filter { $0 == "…" }.count ?? 2) <= 1) == (true, true, true))
    }
    let staleIsl = SessionActivityIslandFacts(attributes: attrs, state: SessionActivityState(phase: .waitingForAnswer, statusLine: "Waiting for your answer", questionHeader: "Which branch", optionLabels: ["main"], asOf: saNow, runningCount: 3), isStale: true)
    let liveIsl = SessionActivityIslandFacts(attributes: attrs, state: SessionActivityState(phase: .running, statusLine: "Running", asOf: saNow), isStale: false)
    #expect((staleIsl.name, staleIsl.claim, liveIsl.name, !liveIsl.name.contains("/"), !liveIsl.name.contains("·"), !liveIsl.name.contains("iphone_remote_use_dsh")) == ("你是本仓", .asOf(saNow), "你是本仓", true, true, true))
  }
  @Test func widgetSourceInvariants() throws {
    let widget = try remoteSource("Widgets/SessionActivityWidget.swift"), faces = try remoteSource("Sources/RemoteKit/SessionActivityFaceViews.swift"), lock = try remoteSource("Widgets/WhaleLockWidget.swift")
    let wCode = commentFree(widget), fCode = commentFree(faces), lCode = commentFree(lock)
    let minStart = try #require(widget.range(of: "minimal: {")), minClose = try #require(widget[minStart.upperBound...].firstIndex(of: "}"))
    let minimal = String(widget[minStart.upperBound..<minClose])
    #expect((minimal.contains("WhaleBadgeIcon("), !minimal.contains("WhaleMark("), !minimal.contains("Text(")) == (true, true, true))
    #expect((callArguments(".activityBackgroundTint(", in: widget), wCode.contains("colorScheme == .dark"), !wCode.contains("runningListThreshold"), wCode.components(separatedBy: "SessionActivityLockFacts(").count - 1 >= 4) == (["platterTint"], true, true, true))
    for tok in ["brandRed", "brandGreen", "brandBlue", "lightAlpha", "darkAlpha"] { #expect(wCode.contains("SessionActivityLockTint.\(tok)")) }
    for text in [wCode, fCode] { #expect((!text.contains(".glassEffect("), !text.contains("Material")) == (true, true)) }
    for step in ["SessionActivityLockMetrics.rowName", "SessionActivityLockMetrics.rowStatus", "SessionActivityLockMetrics.count"] { #expect(lCode.contains(step)) }
    for gone in [".system(.title2", ".system(.caption", "design: .rounded"] { #expect(!lCode.contains(gone)) }
    let lFonts = callArguments(".font(", in: lock)
    #expect((lFonts.count >= 8, lFonts.allSatisfy { $0.hasPrefix(".system(size: LockAccessoryMetrics.") || $0.hasPrefix(".system(size: WidgetRosterMetrics.") }) == (true, true))
    let rStart = try #require(lock.range(of: "MARK: - Rectangle")), rEnd = try #require(lock.range(of: "MARK: - Inline", range: rStart.upperBound..<lock.endIndex))
    let rect = commentFree(String(lock[rStart.lowerBound..<rEnd.lowerBound]))
    #expect((rect.contains("row.name"), !rect.contains("row.title"), rect.contains("WidgetRoster.rowLimit(for: .lockRectangle)"), !rect.contains("workspace"), rect.contains("WhaleCopy.asOf(")) == (true, true, true, true, true))
    func draws(_ tok: String) -> Bool {
      var s = rect.startIndex
      while let r = rect.range(of: "WidgetRosterMetrics." + tok, range: s..<rect.endIndex) {
        let next = rect[r.upperBound...].first ?? " "; if !(next.isLetter || next.isNumber || next == "_") { return true }; s = r.upperBound
      }
      return false
    }
    #expect((draws("name"), draws("status"), !draws("dot")) == (true, true, true))
    let rFonts = callArguments(".font(", in: rect)
    #expect((rFonts.count >= 5, rFonts.allSatisfy { $0.hasPrefix(".system(size: WidgetRosterMetrics.") }) == (true, true))
    var gaps = 0, gs = rect.startIndex
    while gs < rect.endIndex, let r = rect.range(of: "spacing:", range: gs..<rect.endIndex) {
      let val = rect[r.upperBound...].prefix { $0 != "," && $0 != ")" && $0 != "\n" }
      #expect(val.contains("Metrics.")); gaps += 1; gs = r.upperBound
    }
    #expect(gaps >= 2)
    let allFonts = callArguments(".font(", in: widget) + callArguments(".font(", in: faces) + lFonts
    #expect(allFonts.count >= 16)
    for arg in allFonts {
      let tok = String(arg.dropFirst(".system(size: ".count).prefix { $0 != "," && $0 != ")" }).trimmingCharacters(in: .whitespaces)
      #expect((arg.hasPrefix(".system(size: "), tok.first?.isNumber != true, tok.contains("Metrics.")) == (true, true, true))
    }
  }
}
